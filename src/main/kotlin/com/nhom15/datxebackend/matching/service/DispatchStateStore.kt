package com.nhom15.datxebackend.matching.service

import com.nhom15.datxebackend.common.domain.GeoPoint
import com.nhom15.datxebackend.common.enums.RideStatus
import com.nhom15.datxebackend.common.redis.RedisKeys
import com.nhom15.datxebackend.common.redis.RedisTtl
import com.nhom15.datxebackend.config.properties.MatchingProperties
import com.nhom15.datxebackend.ride.entity.Ride
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Service
import java.time.Instant

/** Đóng gói khóa, trường dữ liệu và tham số Lua của luồng dispatch trên Redis. */
@Service
class DispatchStateStore(
    private val redisTemplate: StringRedisTemplate,
    private val properties: MatchingProperties,
) {
    data class Reservation(val driverId: Long, val offerId: String?, val expiresAtMillis: Long?)

    fun acquireTick(rideId: Long, token: String): Boolean =
        redisTemplate.opsForValue().setIfAbsent(RedisKeys.rideTick(rideId.toString()), token, properties.tickLockTtl) == true

    fun unlockTick(rideId: Long, token: String) {
        redisTemplate.execute(DispatchScripts.UNLOCK_TICK, listOf(RedisKeys.rideTick(rideId.toString())), token)
    }

    fun initializeSearch(ride: Ride) {
        val id = ride.id.toString()
        redisTemplate.execute(DispatchScripts.INITIALIZE_SEARCH, listOf(RedisKeys.rideState(id)),
            ride.status.name, ride.customerId.toString(), ride.transmission.name, ride.vehicleType.name,
            ride.pickup.geoPoint.lat.toString(), ride.pickup.geoPoint.lng.toString(),
            RedisTtl.RIDE_STATE.seconds.toString(), ride.redispatchCount.toString())
    }

    /** Đọc trường [name] của trạng thái chuyến trong Redis. Trả `null` nếu trường chưa có. */
    private fun field(rideId: Long, name: String): String? =
        redisTemplate.opsForHash<String, String>().get(RedisKeys.rideState(rideId.toString()), name)

    /** Kiểm tra Redis có ghi nhận chuyến đang ở trạng thái `SEARCHING` hay không. */
    fun isSearching(rideId: Long) = field(rideId, "status") == RideStatus.SEARCHING.name

    /**
     * Đọc tài xế, mã lời mời và hạn phản hồi đang lưu trên chuyến.
     */
    fun reservation(rideId: Long): Reservation? {
        val driverId = field(rideId, "currentDriver")?.toLongOrNull() ?: return null
        return Reservation(driverId, field(rideId, "currentOfferId"), field(rideId, "offerExpiresAt")?.toLongOrNull())
    }

    /** Kiểm tra hàng đợi ứng viên đã rỗng để có thể quét thêm tài xế. */
    fun needsScan(rideId: Long) = redisTemplate.opsForList().size(RedisKeys.rideCandidates(rideId.toString())) == 0L

    /** Đọc chỉ số vòng quét tiếp theo, bắt đầu từ 0 nếu Redis chưa lưu chỉ số hợp lệ. */
    fun nextRound(rideId: Long) = field(rideId, "nextRoundIndex")?.toIntOrNull() ?: 0

    /** Lua nạp ứng viên và tăng chỉ số vòng trong cùng thao tác nếu vòng vẫn còn hợp lệ. */
    fun completeRound(rideId: Long, round: Int, ranked: List<Long>) {
        val id = rideId.toString()
        redisTemplate.execute(DispatchScripts.COMPLETE_ROUND,
            listOf(RedisKeys.rideState(id), RedisKeys.rideCandidates(id)), round.toString(),
            RedisTtl.RIDE_CANDIDATES.seconds.toString(), *ranked.map(Long::toString).toTypedArray())
    }

    /** Trả ID tài xế đã giữ chỗ, hoặc `null` khi Lua chưa giữ được ứng viên. */
    fun reserveNext(rideId: Long, deadline: Instant, offerId: String, token: String): Long? {
        val id = rideId.toString()
        //trả ID khi giữ được tài xế.
        return redisTemplate.execute(DispatchScripts.OFFER_NEXT,
            listOf(RedisKeys.rideState(id), RedisKeys.rideCandidates(id), RedisKeys.rideRejected(id), RedisKeys.DISPATCH_TIMEOUTS),
            id, deadline.toEpochMilli().toString(), properties.offerTimeout.toMillis().toString(),
            properties.rejectedTtl.seconds.toString(), offerId, token)?.toLongOrNull()
    }

    /**
     * Nhả chỗ trong Redis khi chuyến, tài xế và mã lời mời vẫn khớp.
     */
    fun release(rideId: Long, driverId: Long, stat: String, offerId: String): Boolean {
        val id = rideId.toString()
        return redisTemplate.execute(DispatchScripts.RELEASE,
            listOf(RedisKeys.rideState(id), RedisKeys.DISPATCH_TIMEOUTS, RedisKeys.rideRejected(id), RedisKeys.GEO_KEY),
            driverId.toString(), id, stat, properties.rejectedTtl.seconds.toString(), offerId) == 1L
    }

    /**
     * Hoàn tác thao tác nhận lời mời trong Redis nếu vẫn khớp tài xế và mã lời mời, rồi đưa chuyến về `SEARCHING`.
     */
    fun rollbackAccept(rideId: Long, driverId: Long, offerId: String) {
        val id = rideId.toString()
        redisTemplate.execute(DispatchScripts.ROLLBACK_ACCEPT,
            listOf(RedisKeys.rideState(id), RedisKeys.DISPATCH_TIMEOUTS, RedisKeys.rideRejected(id),
                RedisKeys.rideCandidates(id), RedisKeys.GEO_KEY),
            driverId.toString(), id, RideStatus.SEARCHING.name, properties.rejectedTtl.seconds.toString(), offerId)
    }

    /**
     * Đọc vĩ độ và kinh độ đã lưu trong Redis. Trả `null` nếu thiếu một trong hai giá trị hoặc không đọc được số.
     */
    fun driverLocation(driverId: Long): GeoPoint? {
        val position = redisTemplate.opsForHash<String, String>().entries(RedisKeys.driverLocation(driverId.toString()))
        val lat = position["lat"]?.toDoubleOrNull() ?: return null
        val lng = position["lng"]?.toDoubleOrNull() ?: return null
        return GeoPoint(lat, lng)
    }
}
