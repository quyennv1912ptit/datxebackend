package com.nhom15.datxebackend.driver.verification

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.SqlParameterValue
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.ObjectMapper
import java.sql.Types
import java.time.LocalDate
import java.util.UUID

enum class VerificationStatus { SUBMITTED, UNDER_REVIEW, APPROVED, REJECTED, NEEDS_MORE_INFO, REVOKED }

enum class LicenseValidity { NO_EXPIRY, HAS_EXPIRY, UNKNOWN, EXPIRED }

data class LicenseEntitlement(
    val licenseClass: String,
    val kind: LicenseValidity,
    val expiresOn: LocalDate?,
) {
    /** Đánh giá hiệu lực thực tế của hạng bằng lái tại ngày [today] (còn hạn, vô thời hạn, hết hạn hay không rõ). */
    fun validity(today: LocalDate): LicenseValidity = when (kind) {
        LicenseValidity.NO_EXPIRY -> if (expiresOn == null) kind else LicenseValidity.UNKNOWN
        LicenseValidity.HAS_EXPIRY -> when {
            expiresOn == null -> LicenseValidity.UNKNOWN
            expiresOn.isBefore(today) -> LicenseValidity.EXPIRED
            else -> LicenseValidity.HAS_EXPIRY
        }
        else -> kind
    }
}

data class DriverVerificationProjection(
    val status: VerificationStatus,
    val entitlements: List<LicenseEntitlement>,
    val cccdExpiresOn: LocalDate? = null,
    val revision: Long = 0,
    val capabilities: List<ApprovedCapability> = emptyList(),
    val enabledGroups: Set<String> = emptySet(),
    val preferenceVersion: Long = 0,
)

/**
 * Repository JDBC quản lý bảng đọc nhanh `driver_verification_projection` và `driver_capability_preferences`.
 * Chỉ đọc các bản ghi nguồn `native_workflow` và tự động lọc tài khoản đã xóa (`deleted_firebase_uids`).
 */
@Repository
class VerificationProjectionRepository(
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
) {
    /** Ghi trực tiếp kết quả xác minh từ Native Workflow (`native_workflow = true`) kèm năng lực nhóm xe tính từ [grants]. */
    @Transactional
    fun upsertDirectProjection(
        ownerUid: String,
        applicationId: UUID,
        revision: Long,
        status: VerificationStatus,
        entitlements: List<LicenseEntitlement>,
        cccdExpiresOn: LocalDate?,
        capabilityReview: CapabilityReview?,
    ) {
        val today = capabilityToday()
        val granted = grants(
            applicationId = applicationId,
            revision = revision,
            status = status,
            entitlements = entitlements,
            cccdExpiresOn = cccdExpiresOn,
            capabilityReview = capabilityReview,
            today = today,
        )
        jdbc.update(
            """INSERT INTO driver_verification_projection
               (owner_uid, application_id, revision, status, entitlements, cccd_expires_on, approved_capabilities, native_workflow)
               VALUES (?, ?, ?, ?, ?, ?, ?, true)
               ON CONFLICT (owner_uid) DO UPDATE
               SET application_id = EXCLUDED.application_id, native_workflow = true, synced_workflow = false,
                   revision = EXCLUDED.revision,
                   status = EXCLUDED.status,
                   entitlements = EXCLUDED.entitlements,
                   cccd_expires_on = EXCLUDED.cccd_expires_on,
                   approved_capabilities = EXCLUDED.approved_capabilities
               WHERE NOT driver_verification_projection.native_workflow OR (
                   driver_verification_projection.application_id = EXCLUDED.application_id
                   AND driver_verification_projection.revision <= EXCLUDED.revision
               )""",
            ownerUid,
            applicationId,
            revision,
            status.name,
            mapper.writeValueAsString(entitlements),
            SqlParameterValue(Types.DATE, cccdExpiresOn),
            mapper.writeValueAsString(granted),
        )
    }

    /** Tra cứu projection hiện hành theo `firebaseUid` của tài xế. */
    fun current(ownerUid: String): DriverVerificationProjection? = find("p.owner_uid", ownerUid)

    /** Tra cứu projection hiện hành theo mã hồ sơ `applicationId`. */
    fun forApplication(applicationId: UUID): DriverVerificationProjection? = find("p.application_id", applicationId)

    /** Lưu danh sách nhóm xe tài xế đang bật vào bảng `driver_capability_preferences`. */
    fun savePreferences(driverId: Long, revision: Long, nextVersion: Long, enabled: Set<String>) {
        jdbc.update(
            """INSERT INTO driver_capability_preferences (driver_id, approval_revision, version, enabled_groups)
               VALUES (?,?,?,?) ON CONFLICT (driver_id) DO UPDATE SET
               approval_revision=EXCLUDED.approval_revision, version=EXCLUDED.version, enabled_groups=EXCLUDED.enabled_groups""",
            driverId, revision, nextVersion, mapper.writeValueAsString(enabled.sorted()),
        )
    }

    /**
     * Preserves previously enabled capability groups that remain approved after re-verification.
     */
    fun reconcilePreferences(ownerUid: String, newRevision: Long, approvedGroupIds: Set<String>) {
        val row = jdbc.query(
            """SELECT d.id, prefs.version, prefs.enabled_groups
               FROM drivers d
               JOIN driver_capability_preferences prefs ON prefs.driver_id = d.id
               WHERE d.firebase_uid = ?""",
            { rs, _ ->
                Triple(
                    rs.getLong("id"),
                    rs.getLong("version"),
                    rs.getString("enabled_groups"),
                )
            },
            ownerUid,
        ).firstOrNull() ?: return
        val (driverId, version, rawEnabled) = row
        val factory = mapper.typeFactory
        val priorEnabled: List<String> = mapper.readValue(
            rawEnabled ?: "[]",
            factory.constructCollectionType(List::class.java, String::class.java),
        )
        val preserved = priorEnabled.filter { it in approvedGroupIds }.distinct().sorted()
        jdbc.update(
            """UPDATE driver_capability_preferences
               SET approval_revision = ?, version = ?, enabled_groups = ?
               WHERE driver_id = ?""",
            newRevision,
            version + 1L,
            mapper.writeValueAsString(preserved),
            driverId,
        )
    }

    private fun hasTombstoneTable(): Boolean =
        jdbc.queryForObject("SELECT to_regclass('deleted_firebase_uids') IS NOT NULL", Boolean::class.java) == true

    /** Truy vấn lõi đọc projection của `native_workflow` và loại trừ các tài khoản đã xóa (`deleted_firebase_uids`). */
    private fun find(column: String, value: Any): DriverVerificationProjection? {
        val tombstoneClause = if (hasTombstoneTable()) {
            " AND NOT EXISTS (SELECT 1 FROM deleted_firebase_uids t WHERE t.firebase_uid = p.owner_uid)"
        } else {
            ""
        }
        return jdbc.query(
            """SELECT p.status, p.revision, p.entitlements, p.cccd_expires_on, p.approved_capabilities,
                      prefs.version, prefs.enabled_groups
               FROM driver_verification_projection p
               LEFT JOIN drivers d ON d.firebase_uid=p.owner_uid
               LEFT JOIN driver_capability_preferences prefs ON prefs.driver_id=d.id AND prefs.approval_revision=p.revision
               WHERE $column=? AND p.native_workflow$tombstoneClause""",
            { rs, _ ->
                val factory = mapper.typeFactory
                fun <T> readList(columnName: String, element: Class<T>): List<T> =
                    mapper.readValue(
                        rs.getString(columnName) ?: "[]",
                        factory.constructCollectionType(List::class.java, element),
                    )
                DriverVerificationProjection(
                    status = VerificationStatus.valueOf(rs.getString("status")),
                    entitlements = readList("entitlements", LicenseEntitlement::class.java),
                    cccdExpiresOn = rs.getObject("cccd_expires_on", LocalDate::class.java),
                    revision = rs.getLong("revision"),
                    capabilities = readList("approved_capabilities", ApprovedCapability::class.java),
                    enabledGroups = readList("enabled_groups", String::class.java).toSet(),
                    preferenceVersion = rs.getLong("version"),
                )
            },
            value,
        ).firstOrNull()
    }
}
