package com.nhom15.datxebackend.driver.verification

import com.nhom15.datxebackend.common.enums.DriverStatus
import com.nhom15.datxebackend.common.enums.Transmission
import com.nhom15.datxebackend.common.enums.VehicleType
import com.nhom15.datxebackend.driver.entity.Driver
import com.nhom15.datxebackend.ride.entity.Ride
import com.nhom15.datxebackend.vehicle.catalog.VehicleCatalog
import org.springframework.stereotype.Service
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Cổng kiểm tra quyền hoạt động chung (Single Gatekeeper) của tài xế dựa trên bảng `driver_verification_projection`.
 * Được các module điều phối/chuyến đi gọi để quyết định tài xế có được Online, nhận chuyến hay tiếp tục Online sau chuyến.
 */
@Service
class DriverVerificationEligibility(
    private val projection: VerificationProjectionRepository,
) {
    /** Trả về trạng thái xác minh hiển thị thống nhất cho tài xế (`SUSPENDED`, `APPROVED`, `REJECTED`, `PENDING`). */
    fun displayedStatus(driver: Driver): String {
        if (driver.verificationStatus == "SUSPENDED") return "SUSPENDED"
        return when (projection.current(driver.firebaseUid)?.status) {
            VerificationStatus.APPROVED -> "APPROVED"
            VerificationStatus.REJECTED, VerificationStatus.REVOKED -> "REJECTED"
            else -> "PENDING"
        }
    }

    /** Xác định trạng thái tài xế sau khi hoàn thành chuyến (tự hạ `OFFLINE` nếu giấy tờ vừa hết hạn/bị thu hồi). */
    fun statusAfterRide(driver: Driver): DriverStatus {
        if (driver.status == DriverStatus.BLOCKED) {
            driver.onlineVehicleType = null
            return DriverStatus.BLOCKED
        }
        val onlineType = driver.onlineVehicleType
        if (onlineType != null && mayGoOnline(driver, onlineType)) {
            return DriverStatus.ONLINE
        }
        driver.onlineVehicleType = null
        return DriverStatus.OFFLINE
    }

    /** Kiểm tra tài xế có đủ điều kiện lái mọi nhóm xe khớp `(type, transmission)` hay không. */
    fun mayDrive(
        driver: Driver,
        type: VehicleType,
        transmission: Transmission?,
    ): Boolean {
        if (type !in VehicleCatalog.bookingTypes) return false
        val today = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"))
        if (driver.isFlagged == true || driver.deletedAt != null || driver.verificationStatus == "SUSPENDED" || driver.accountStatus != "ACTIVE" || driver.status == DriverStatus.BLOCKED) {
            return false
        }
        val record = projection.current(driver.firebaseUid) ?: return false
        if (record.status != VerificationStatus.APPROVED || record.cccdExpiresOn?.isBefore(today) == true) return false
        return coversTrip(record.effectiveGroups(today), type, transmission)
    }

    /** Kiểm tra tài xế có đủ điều kiện nhận (`starting = false`) hoặc bắt đầu (`starting = true`) một chuyến cụ thể tại `max(now, scheduledAt)`. */
    fun mayDriveForRide(
        driver: Driver,
        ride: Ride,
        starting: Boolean = false,
        now: Instant = Instant.now(),
    ): Boolean {
        if (driver.onlineVehicleType != ride.vehicleType ||
            driver.status != (if (starting) DriverStatus.BUSY else DriverStatus.ONLINE)
        ) return false
        if (driver.isFlagged == true || driver.deletedAt != null || driver.verificationStatus == "SUSPENDED" || (!starting && driver.accountStatus != "ACTIVE")) return false
        val record = projection.current(driver.firebaseUid) ?: return false
        val date = maxOf(now, ride.scheduledAt ?: now).atZone(ZoneId.of("Asia/Ho_Chi_Minh")).toLocalDate()
        val enabled = record.effectiveGroups(date)
        val snapshot = ride.vehicleBookingSnapshot
        val exact = snapshot?.capabilityGroupId
        if (exact == null) {
            if (snapshot != null && snapshot.capabilityStatus != "NEEDS_DETAILS") return false
            return coversTrip(enabled, ride.vehicleType, ride.transmission)
        }
        if (snapshot.catalogVersion != VehicleCatalog.VERSION || snapshot.capabilityStatus != "CUSTOMER_DECLARED") return false
        return exact in enabled && supportedCapabilityGroups.any {
            it.id == exact && it.vehicleType == ride.vehicleType &&
                (it.transmission == null || it.transmission == ride.transmission)
        }
    }

    /** Kiểm tra tài xế có ít nhất 1 nhóm xe hiệu lực thuộc [type] để bật trạng thái ONLINE. */
    fun mayGoOnline(driver: Driver, type: VehicleType): Boolean {
        if (driver.isFlagged == true || driver.deletedAt != null || driver.verificationStatus == "SUSPENDED" || driver.accountStatus != "ACTIVE" || driver.status == DriverStatus.BLOCKED) return false
        val record = projection.current(driver.firebaseUid) ?: return false
        return coversOnline(record.effectiveGroups(capabilityToday()), type)
    }
}
