package com.nhom15.datxebackend.driver.verification

import com.nhom15.datxebackend.common.enums.Transmission
import com.nhom15.datxebackend.common.enums.VehicleType
import com.nhom15.datxebackend.vehicle.catalog.VehicleCatalog
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * Khai báo mô hình năng lực nhóm xe ([CapabilityReview], [ApprovedCapability]) và các hàm thuần
 * tính toán nhóm xe được cấp khi duyệt ([grants]), nhóm xe hiệu lực ([effectiveGroups]) và phạm vi bao phủ chuyến/online.
 */
data class CapabilityReview(
    val policyVersion: String,
    // Approval requests omit this value. The service binds it to the stored submission before granting capabilities.
    val submissionRevision: Long = 0,
    val issuedOn: LocalDate,
    val restriction: LicenseRestriction,
    val restrictionCode: String? = null,
    val selectedGroupIds: List<String>,
)

data class ApprovedCapability(
    val groupId: String,
    val applicationId: UUID,
    val submissionRevision: Long,
    val approvalRevision: Long,
    val policyVersion: String,
    val entitlements: List<LicenseEntitlement>,
) {
    /** Kiểm tra năng lực nhóm xe còn khớp phiên bản chính sách hiện hành và còn ít nhất 1 hạng GPLX chưa hết hạn. */
    fun valid(today: LocalDate) = policyVersion == LicenseEligibilityPolicy.VERSION &&
        entitlements.any { it.validity(today) in setOf(LicenseValidity.NO_EXPIRY, LicenseValidity.HAS_EXPIRY) }
}

internal val supportedCapabilityGroups
    get() = VehicleCatalog.groups.filter { it.active && it.supported }
/** Lấy ngày hiện tại theo múi giờ Việt Nam (`Asia/Ho_Chi_Minh`) để đối chiếu hạn giấy tờ. */
internal fun capabilityToday(): LocalDate = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"))

/** Đánh giá [LicenseEligibilityPolicy] cho từng nhóm xe Admin chọn và trả về danh sách [ApprovedCapability] hợp lệ. */
internal fun grants(
    applicationId: UUID,
    revision: Long,
    status: VerificationStatus,
    entitlements: List<LicenseEntitlement>,
    cccdExpiresOn: LocalDate? = null,
    capabilityReview: CapabilityReview?,
    today: LocalDate,
): List<ApprovedCapability> {
    val review = capabilityReview ?: return emptyList()
    if (status != VerificationStatus.APPROVED || review.policyVersion != LicenseEligibilityPolicy.VERSION ||
        review.submissionRevision !in 1L until revision || cccdExpiresOn?.isBefore(today) == true ||
        review.selectedGroupIds.size !in 1..20
    ) return emptyList()
    // A restriction code must be attributable to one entitlement in this document.
    if ((review.restrictionCode != null || review.restriction != LicenseRestriction.VERIFIED_NONE) &&
        entitlements.size != 1) return emptyList()
    val policy = LicenseEligibilityPolicy()
    return supportedCapabilityGroups.filter { it.id in review.selectedGroupIds }.mapNotNull { group ->
        val valid = entitlements.filter { entry ->
            val evidence = LicenseEvidence(listOf(entry.licenseClass), review.issuedOn, entry.expiresOn,
                when (entry.validity(today)) {
                    LicenseValidity.NO_EXPIRY -> true
                    LicenseValidity.HAS_EXPIRY -> false
                    else -> return@filter false
                }, review.restriction, review.restrictionCode)
            policy.evaluate(evidence, group, LicensePurpose.PAID_DRIVER, today).status == Eligibility.ELIGIBLE
        }
        if (valid.isEmpty()) null else ApprovedCapability(group.id, applicationId,
            review.submissionRevision, revision, review.policyVersion, valid)
    }
}

/** Trả về tập `groupId` thực sự có hiệu lực (hồ sơ APPROVED, CCCD & GPLX còn hạn và tài xế đang bật). */
internal fun DriverVerificationProjection.effectiveGroups(today: LocalDate): Set<String> =
    if (status != VerificationStatus.APPROVED || cccdExpiresOn?.isBefore(today) == true) emptySet()
    else capabilities.filter { it.approvalRevision == revision && it.groupId in enabledGroups && it.valid(today) }
        .mapTo(mutableSetOf()) { it.groupId }

/** Kiểm tra tập nhóm xe hiệu lực có bao phủ toàn bộ nhóm xe hỗ trợ khớp `(type, transmission)` cho chuyến đi hay không. */
internal fun coversTrip(groups: Set<String>, type: VehicleType, transmission: Transmission?): Boolean {
    val possible = supportedCapabilityGroups.filter {
        it.vehicleType == type && (transmission == null || it.transmission == null || it.transmission == transmission)
    }
    return possible.isNotEmpty() && possible.all { it.id in groups }
}

/** Kiểm tra có ít nhất 1 nhóm xe hiệu lực thuộc [type] để tài xế được phép bật trạng thái ONLINE. */
internal fun coversOnline(groups: Set<String>, type: VehicleType): Boolean =
    supportedCapabilityGroups.any { it.vehicleType == type && it.id in groups }
