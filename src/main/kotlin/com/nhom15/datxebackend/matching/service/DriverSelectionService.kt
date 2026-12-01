package com.nhom15.datxebackend.matching.service

import com.nhom15.datxebackend.driver.entity.Driver
import com.nhom15.datxebackend.common.port.NearbyDriverQueryPort
import com.nhom15.datxebackend.ride.repository.DispatchOfferRepository
import com.nhom15.datxebackend.common.util.GeoUtils
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import com.nhom15.datxebackend.ride.entity.Ride
import com.nhom15.datxebackend.ride.repository.RideRepository
import com.nhom15.datxebackend.common.enums.RideStatus
import com.nhom15.datxebackend.driver.repository.DriverRepository
import com.nhom15.datxebackend.common.enums.DriverStatus
import com.nhom15.datxebackend.common.enums.Transmission
import com.nhom15.datxebackend.common.enums.VehicleType
import com.nhom15.datxebackend.config.properties.DriverRanking
import com.nhom15.datxebackend.config.properties.MatchingProperties
import com.nhom15.datxebackend.matching.dto.RankedDriverDTO
import com.nhom15.datxebackend.common.port.NearbyDriver
import com.nhom15.datxebackend.driver.verification.DriverVerificationEligibility

@Service
class DriverSelectionService(
    private val driverRepository: DriverRepository,
    private val properties: MatchingProperties,
    @org.springframework.beans.factory.annotation.Value("\${wallet.minimum-credit:50000}") private val minimumCredit: Long = 50_000,
    private val verification: DriverVerificationEligibility,
    private val state: DispatchStateStore,
    private val nearbyDriverQueryPort: NearbyDriverQueryPort,
    private val offers: DispatchOfferRepository,
    private val rides: RideRepository,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Nạp ứng viên khi hàng đợi rỗng và trả về liệu phiên tìm đã quét đến bán kính lớn nhất hay chưa. */
    fun prepareRound(ride: Ride): Boolean {
        val rideId = ride.id
        val round = state.nextRound(rideId)
        val maxRound = properties.searchRadiiKm.lastIndex
        if (!state.needsScan(rideId)) return round > maxRound
        val attempted = offers.attemptedDrivers(rideId)
        val radius = properties.searchRadiiKm[minOf(round, maxRound)]
        // Lấy thêm kết quả để bù cho các tài xế đã được mời sẽ bị loại khỏi danh sách.
        val nearby = nearbyDriverQueryPort.findNearbyDrivers(ride.pickup.geoPoint,
            radius, properties.candidateScanLimit.toLong() + attempted.size)
        val eligible = filterAndRankDrivers(nearby, ride.vehicleType, ride.transmission, radius, ride)
        val ignored = offers.ignoredCounts(eligible.map { it.driverId }, properties.ignoredWindow)
        val ordered = if (properties.rankingMode == DriverRanking.DISTANCE) {
            eligible.sortedWith(compareBy(
                { (ignored[it.driverId] ?: 0) >= properties.ignoredThreshold },
                { it.distance },
            ))
        } else {
            eligible.sortedByDescending {
                it.score - if ((ignored[it.driverId] ?: 0) >= properties.ignoredThreshold) properties.ignoredPenalty else 0.0
            }
        }
        val ranked = ordered.map { it.driverId }
            .filterNot { it.toString() in attempted }.take(properties.maxCandidatesPerRound)
        log.info("Dispatch scan ride={} round={} radiusKm={} nearby={} eligible={} selected={} attempted={}",
            rideId, round, radius, nearby.size, eligible.size, ranked.size, attempted.size)
        state.completeRound(rideId, round, ranked)
        return round >= maxRound
    }

    /**
     * Lọc tài xế theo khoảng cách, số dư và điều kiện lái, rồi xếp theo khoảng cách hoặc điểm.
     */
    fun filterAndRankDrivers(
        nearbyDrivers: List<NearbyDriver>,
        requiredVehicleType: VehicleType,
        requiredTransmission: Transmission,
        radiusKm: Double,
        ride: Ride? = null,
    ): List<RankedDriverDTO> {
        if (nearbyDrivers.isEmpty()) return emptyList()
        require(radiusKm > 0.0) { "radiusKm phải lớn hơn 0" }
        if (!verification.currentAtSource()) return emptyList()

        // Tải hồ sơ tài xế theo lô để ghép với kết quả tìm kiếm theo vị trí.
        val driversById: Map<Long, Driver> = driverRepository
            .findAllById(nearbyDrivers.map { it.driverId })
            .associateBy { it.id }
        return nearbyDrivers
            .mapNotNull { nearby ->
                val driver = driversById[nearby.driverId] ?: return@mapNotNull null
                if (!nearby.distanceKm.isFinite() ||
                    nearby.distanceKm !in 0.0..radiusKm || (driver.creditBalance ?: 0) < minimumCredit ||
                    !(if (ride == null) isEligible(driver, requiredVehicleType, requiredTransmission, verifySource = false)
                    else verification.mayDriveForRide(driver, ride, verifySource = false))) {
                    return@mapNotNull null
                }

                RankedDriverDTO(
                    driverId = nearby.driverId,
                    distance = nearby.distanceKm,
                    score = calculateScore(driver, nearby.distanceKm, radiusKm)
                )
            }
            .let { drivers ->
                if (properties.rankingMode == DriverRanking.DISTANCE) drivers.sortedBy { it.distance }
                else drivers.sortedByDescending { it.score }
            }
    }

    /**
     * Kiểm tra tài xế đang trực tuyến, đủ số dư và được phép lái loại xe, hộp số yêu cầu.
     */
    fun isEligible(
        driver: Driver, requiredVehicleType: VehicleType, requiredTransmission: Transmission,
        verifySource: Boolean = true,
    ): Boolean {
        if (driver.status != DriverStatus.ONLINE) return false
        if ((driver.creditBalance ?: 0) < minimumCredit) return false
        if (driver.onlineVehicleType != requiredVehicleType) return false
        return verification.mayDrive(driver, requiredVehicleType, requiredTransmission, verifySource)
    }

    /** Khóa bản ghi chuyến và tài xế để kiểm tra lại điều kiện trước khi gọi [record] trong cùng giao dịch. */
    @Transactional
    fun recordOfferIfEligible(ride: Ride, driverId: Long, record: () -> Boolean): Boolean {
        val current = rides.findByIdForUpdate(ride.id).orElse(null) ?: return false
        if (current.status != RideStatus.SEARCHING || current.redispatchCount != ride.redispatchCount) return false
        val driver = driverRepository.findByIdForUpdate(driverId).orElse(null) ?: return false
        if ((driver.creditBalance ?: 0) < minimumCredit ||
            !verification.mayDriveForRide(driver, current)
        ) return false
        // Vị trí có thể đã đổi từ lúc quét. Kiểm tra lại trước khi lưu lời mời.
        val point = state.driverLocation(driverId) ?: return false
        if (!GeoUtils.isValid(point) || GeoUtils.distanceKm(point, ride.pickup.geoPoint) > properties.searchRadiiKm.last()) {
            return false
        }
        return record()
    }

    /** Tính điểm từ đánh giá và kinh nghiệm, rồi trừ điểm theo tỷ lệ khoảng cách trên bán kính tìm. */
    private fun calculateScore(driver: Driver, distanceKm: Double, radiusKm: Double): Double {
        val rating = driver.averageRating
        val experience = driver.yearsOfExperience ?: 0

        var score = 0.0

        score += (rating ?: 5.0) * 10.0

        score += (experience * 2.0).coerceAtMost(10.0)

        // Giữ ảnh hưởng của rating khi tìm ở các vòng bán kính lớn hơn.
        score -= (distanceKm / radiusKm).coerceIn(0.0, 1.0) * 10.0

        return score
    }
}
