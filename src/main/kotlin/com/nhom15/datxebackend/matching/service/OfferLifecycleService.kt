package com.nhom15.datxebackend.matching.service

import com.nhom15.datxebackend.common.enums.RideStatus
import com.nhom15.datxebackend.ride.entity.Ride
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.util.UUID
import com.nhom15.datxebackend.config.properties.MatchingProperties
import com.nhom15.datxebackend.notification.api.NotificationPort
import com.nhom15.datxebackend.notification.api.Recipient
import com.nhom15.datxebackend.notification.dto.OfferClosedPayload
import com.nhom15.datxebackend.ride.repository.DispatchOffer
import com.nhom15.datxebackend.ride.repository.DispatchOfferRepository
import com.nhom15.datxebackend.ride.repository.RideRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

@Service
class OfferLifecycleService(
    private val state: DispatchStateStore,
    private val properties: MatchingProperties,
    private val offers: DispatchOfferRepository,
    private val notificationPort: NotificationPort,
    private val rides: RideRepository,
    private val selectionService: DriverSelectionService,
    private val rideOfferBuilder: RideOfferBuilder,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    private val log = LoggerFactory.getLogger(javaClass)

    enum class IssueResult { SENT, NO_CANDIDATE, INELIGIBLE }

    /**
     * Trả hạn phản hồi cộng thời gian đệm nếu lời mời trong cơ sở dữ liệu vẫn đang chờ xử lý.
     * Trả `null` nếu không có lời mời đang chờ hoặc sau khi đã thử xử lý lời mời đến hạn.
     */
    fun outstandingDeadline(rideId: Long): Instant? {
        val offer = offers.outstanding(rideId) ?: return null
        val deadline = offer.expiresAt.plus(properties.offerGrace)
        if (clock.instant().isBefore(deadline)) return deadline
        expire(offer)
        return null
    }

    /**
     * Kiểm tra lượt giữ chỗ trên Redis sau khi đã xét lời mời trong cơ sở dữ liệu.
     */
    fun readyForOffer(rideId: Long): Boolean {
        if (!state.isSearching(rideId)) return false
        val reservation = state.reservation(rideId) ?: return true
        val offerId = reservation.offerId ?: return false
        val expiry = reservation.expiresAtMillis ?: Long.MAX_VALUE
        if (expiry + properties.offerGrace.toMillis() > clock.millis()) return false
        release(rideId, reservation.driverId, "ignored", offerId)
        return true
    }

    /**
     * Giữ chỗ cho một tài xế, kiểm tra lại điều kiện và lưu lời mời trước khi thử gửi thông báo.
     */
    fun issueNext(ride: Ride, deadline: Instant, token: String): IssueResult {
        val rideId = ride.id
        val offerId = UUID.randomUUID().toString()
        // Giữ tài xế trong lúc kiểm tra lại để chuyến khác không đồng thời chọn cùng người.
        val driverId = state.reserveNext(rideId, deadline, offerId, token) ?: return IssueResult.NO_CANDIDATE
        val offer = DispatchOffer(offerId, rideId, driverId, deadline, ride.redispatchCount)
        // Ghi offer trong cùng giao dịch với bước kiểm tra lại điều kiện.
        if (!selectionService.recordOfferIfEligible(ride, driverId) { offers.record(offer) }) {
            release(rideId, driverId, "unreachable", offerId)
            return IssueResult.INELIGIBLE
        }
        log.info("Dispatch offer={} ride={} driver={} generation={} deadline={}", offerId, rideId, driverId, ride.redispatchCount, deadline)
        runCatching { notificationPort.send(Recipient.Driver(driverId), rideOfferBuilder.build(rideId, driverId, deadline.toEpochMilli(), offerId)) }
            .onFailure { log.warn("Offer {} remains available via REST after notification failure", offerId, it) }
        return IssueResult.SENT
    }

    /**
     * Khóa bản ghi chuyến rồi nhả tài xế và đóng đúng lời mời nếu chuyến còn `SEARCHING`.
     * Trả `true` nếu đã nhả chỗ ở Redis hoặc đóng được bản ghi lời mời.
     */
    fun release(rideId: Long, driverId: Long, stat: String, offerId: String): Boolean = transaction.execute {
        val ride = rides.findByIdForUpdate(rideId).orElse(null) ?: return@execute false
        if (ride.status != RideStatus.SEARCHING) return@execute false
        releaseLocked(rideId, driverId, stat, offerId, ride.redispatchCount)
    } == true

    /**
     * Dọn lời mời khi bên gọi đang giữ khóa bản ghi chuyến.
     * Nếu Redis đã nhận chuyến nhưng lời mời tương ứng vẫn đang chờ trong cơ sở dữ liệu, thử hoàn tác Redis.
     */
    private fun releaseLocked(rideId: Long, driverId: Long, stat: String, offerId: String, generation: Int): Boolean {
        val released = state.release(rideId, driverId, stat, offerId)
        if (!released) {
            val outstanding = offers.outstanding(rideId)
            // Nếu luồng nhận chuyến dừng trước khi DB commit, hoàn tác lượt giữ chỗ tương ứng trong Redis.
            if (outstanding?.offerId == offerId && outstanding.driverId == driverId && outstanding.generation == generation) {
                state.rollbackAccept(rideId, driverId, offerId)
            }
        }
        val closed = offers.close(offerId, if (stat == "rejected") "REJECTED" else "IGNORED", driverId, rideId)
        return released || closed
    }

    /**
     * Đóng lời mời đã đến hạn nếu chuyến còn tìm tài xế và lời mời vẫn đang chờ.
     * Thử thông báo cho tài xế sau khi giao dịch xác nhận đã xử lý lời mời.
     */
    fun expire(offer: DispatchOffer) {
        val released = transaction.execute {
            val ride = rides.findByIdForUpdate(offer.rideId).orElse(null) ?: return@execute false
            // Đối chiếu lại offer sau khi khóa chuyến vì tài xế có thể vừa phản hồi.
            if (ride.status != RideStatus.SEARCHING || offers.outstanding(offer.rideId) != offer) return@execute false
            releaseLocked(offer.rideId, offer.driverId, "ignored", offer.offerId, ride.redispatchCount)
        }
        if (released == true) {
            runCatching { notificationPort.send(Recipient.Driver(offer.driverId), OfferClosedPayload.expired(offer.rideId)) }
        }
    }
}
