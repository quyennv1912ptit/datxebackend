package com.nhom15.datxebackend.matching.service

import com.nhom15.datxebackend.common.enums.RideStatus
import com.nhom15.datxebackend.config.properties.MatchingProperties
import com.nhom15.datxebackend.config.properties.ScheduledRideProperties
import com.nhom15.datxebackend.ride.event.RideNoDriverFound
import com.nhom15.datxebackend.ride.entity.RideType
import com.nhom15.datxebackend.ride.repository.*
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Clock
import java.time.Instant
import java.util.UUID

@Service
class RideDispatchService(
    private val state: DispatchStateStore,
    private val selectionService: DriverSelectionService,
    private val matchingProperties: MatchingProperties,
    private val publisher: ApplicationEventPublisher,
    private val lifecycle: OfferLifecycleService,
    private val rideRepository: RideRepository,
    private val outbox: RideDispatchOutboxRepository,
    private val scheduled: ScheduledRideProperties,
    private val clock: Clock,
) {
    private val minResumeDelay = Duration.ofMillis(100)

    /**
     * Xử lý một lượt tìm tài xế và thử phát lời mời nếu chuyến còn đủ thời gian.
     */
    fun dispatchRide(rideId: Long): Duration? {
        val initial = rideRepository.findById(rideId).orElse(null) ?: return null
        if (initial.status != RideStatus.SEARCHING) return null
        val token = UUID.randomUUID().toString()
        if (!state.acquireTick(rideId, token)) {
            return matchingProperties.rescanDelay
        }
        try {
            // Đọc lại sau khi lấy khóa vì trạng thái chuyến có thể đã đổi từ lần đọc đầu.
            val ride = rideRepository.findById(rideId).orElse(null) ?: return null
            if (ride.status != RideStatus.SEARCHING) return null
            val expires = ride.searchExpiresAt ?: return matchingProperties.rescanDelay
            if (!clock.instant().isBefore(expires)) {
                publisher.publishEvent(RideNoDriverFound(rideId))
                return null
            }

            val isScheduled = ride.type == RideType.SCHEDULED

            state.initializeSearch(ride)
            lifecycle.outstandingDeadline(rideId)?.let { return offerWakeDelay(it, expires, isScheduled) }
            if (!lifecycle.readyForOffer(rideId)) return matchingProperties.rescanDelay
            val remaining = timeUntil(expires)
            if (remaining < matchingProperties.offerTimeout) {
                return if (isScheduled) remaining else minOf(matchingProperties.rescanDelay, remaining)
            }

            val maxRadiusReached = selectionService.prepareRound(ride)
            val deadline = clock.instant().plus(matchingProperties.offerTimeout)
            if (deadline > expires) return if (isScheduled) timeUntil(expires) else matchingProperties.rescanDelay

            return when (lifecycle.issueNext(ride, deadline, token)) {
                OfferLifecycleService.IssueResult.SENT -> offerWakeDelay(deadline.plus(matchingProperties.offerGrace), expires, isScheduled)
                OfferLifecycleService.IssueResult.INELIGIBLE -> matchingProperties.rescanDelay
                OfferLifecycleService.IssueResult.NO_CANDIDATE ->
                    if (isScheduled && maxRadiusReached) minOf(scheduled.idleRescanDelay, timeUntil(expires))
                    else matchingProperties.rescanDelay
            }
        } finally {
            // Nếu khóa đã hết hạn và lượt khác lấy lại, token cũ không thể xóa khóa mới.
            state.unlockTick(rideId, token)
        }
    }

    /** Tính thời gian còn lại tới [deadline]. Trả khoảng thời gian bằng 0 nếu đã đến hoặc qua hạn. */
    private fun timeUntil(deadline: Instant): Duration =
        Duration.between(clock.instant(), deadline).coerceAtLeast(Duration.ZERO)

    /**
     * Tính thời gian chờ trước khi worker kiểm tra lại lời mời.
     */
    private fun offerWakeDelay(offerDeadline: Instant, searchDeadline: Instant, isScheduled: Boolean): Duration {
        // Với chuyến đặt trước, hẹn worker theo hạn tìm nếu mốc đó đến trước hạn dọn offer.
        val wakeAt = if (isScheduled) minOf(offerDeadline, searchDeadline) else offerDeadline
        return timeUntil(wakeAt).coerceAtLeast(minResumeDelay)
    }

    /** Đưa chuyến vào outbox để worker xử lý lượt tìm hoặc mời tài xế tiếp theo. */
    fun sendOfferToNextDriver(rideId: Long) = outbox.schedule(rideId)
}
