package com.nhom15.datxebackend.matching.service

import com.nhom15.datxebackend.config.properties.MatchingProperties
import com.nhom15.datxebackend.common.domain.GeoPoint
import com.nhom15.datxebackend.common.exception.NotFoundException
import com.nhom15.datxebackend.common.redis.RedisKeys
import com.nhom15.datxebackend.common.util.GeoUtils.distanceKm
import com.nhom15.datxebackend.common.util.roundToNearestThousandVnd
import com.nhom15.datxebackend.payment.service.WalletService
import com.nhom15.datxebackend.notification.dto.CustomerBrief
import com.nhom15.datxebackend.notification.dto.RideOfferPayload
import com.nhom15.datxebackend.notification.dto.VehicleInfo
import com.nhom15.datxebackend.notification.dto.toDto
import com.nhom15.datxebackend.customer.repository.CustomerRepository
import com.nhom15.datxebackend.ride.repository.RideRepository

import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Component
class RideOfferBuilder(
    private val rideRepository: RideRepository,
    private val redisTemplate: StringRedisTemplate,
    private val customerRepository: CustomerRepository,
    private val properties: MatchingProperties,
) {
    /**
     * Tạo dữ liệu lời mời gồm điểm đón, điểm trả, thời gian, giá dự kiến và số tiền tài xế nhận.
     * Nếu thiếu vị trí tài xế, vẫn trả về lời mời nhưng bỏ trống khoảng cách và thời gian đến điểm đón.
     */
    fun build(rideId: Long, driverId: Long, expiresAt: Long, offerId: String = ""): RideOfferPayload {
        val ride = rideRepository.findByIdOrNull(rideId)
            ?: throw NotFoundException(message = "Không tìm thấy chuyến $rideId")

        val customer = customerRepository.findByIdOrNull(ride.customerId)

        val location = redisTemplate.opsForHash<String, String>()
            .entries(RedisKeys.driverLocation(driverId.toString()))
        val storedLat = location["lat"]?.toDoubleOrNull()
        val storedLng = location["lng"]?.toDoubleOrNull()
        val driverLocation = if (storedLat != null && storedLng != null) {
            GeoPoint(storedLat, storedLng)
        } else {
            redisTemplate.opsForGeo().position(RedisKeys.GEO_KEY, driverId.toString())
                ?.firstOrNull()?.let { GeoPoint(it.y, it.x) }
        }
        // Losing a GPS fix after reservation must not make a valid offer impossible to read.
        val toPickupKm = driverLocation?.let { distanceKm(it, ride.pickup.geoPoint) }
        val straightKm = distanceKm(ride.pickup.geoPoint, ride.dropoff.geoPoint)

        val routeKm = (ride.routeDistanceMeters ?: 0.0) / 1000.0
        val tripKm = ride.distanceKm
            ?: routeKm.takeIf { it > 0 }
            ?: (straightKm * ROAD_FACTOR)
        val tripMin = ride.routeDurationSeconds?.let { ceil(it / 60.0).toInt() } ?: minutesFor(tripKm)

        return RideOfferPayload(
            rideId = ride.id,
            expiresAt = expiresAt,
            offerId = offerId,
            serverTime = System.currentTimeMillis(),
            clientExpiresAt = expiresAt - properties.clientOfferGrace.toMillis(),
            pickup = ride.pickup.toDto(),
            dropoff = ride.dropoff.toDto(),
            distanceToPickupKm = toPickupKm?.let(::round1),
            etaToPickupMin = toPickupKm?.let(::minutesFor),
            tripDistanceKm = round1(tripKm),
            estDurationMin = tripMin,
            // Giá dự kiến đã trừ ưu đãi. Thu nhập tài xế được tính từ giá gốc.
            fareEstimate = (ride.fareEstimate - ride.discountAmount).coerceAtLeast(0).roundToNearestThousandVnd(),
            driverEarning = WalletService.driverNetEarning(ride.fareEstimate),
            paymentMethod = ride.paymentMethod,
            vehicle = VehicleInfo(ride.vehicleType, ride.transmission),
            customer = CustomerBrief(
                displayName = customer?.fullName?.substringAfterLast(' ')?.takeIf { it.isNotBlank() } ?: "Khách",
                rating = customer?.averageRating ?: 5.0
            ),
            pickupNote = ride.pickupNote,
            note = ride.note,
            scheduledAt = ride.scheduledAt,
        )
    }

    /** Ước tính số phút theo tốc độ trung bình, làm tròn lên và trả ít nhất một phút. */
    private fun minutesFor(km: Double): Int =
        ceil(km / AVG_SPEED_KMH * 60).toInt().coerceAtLeast(1)

    /** Làm tròn giá trị tới một chữ số thập phân. */
    private fun round1(x: Double): Double = (x * 10).roundToInt() / 10.0

    private companion object {
        const val AVG_SPEED_KMH = 25.0
        const val ROAD_FACTOR = 1.3
        const val DRIVER_SHARE = 0.8
    }
}
