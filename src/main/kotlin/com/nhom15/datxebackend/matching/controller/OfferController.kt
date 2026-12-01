package com.nhom15.datxebackend.matching.controller

import com.nhom15.datxebackend.common.api.ErrorCode
import com.nhom15.datxebackend.common.exception.AppException
import com.nhom15.datxebackend.common.api.ApiResponse
import com.nhom15.datxebackend.common.exception.ConflictException
import com.nhom15.datxebackend.common.security.AuthUser
import com.nhom15.datxebackend.common.security.CurrentUser
import com.nhom15.datxebackend.matching.service.RideAcceptanceService
import com.nhom15.datxebackend.notification.dto.RideOfferPayload
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

data class OfferResponseRequest(@field:jakarta.validation.constraints.NotBlank val offerId: String)

@RestController
@RequestMapping("/api/driver/offers")
@PreAuthorize("hasRole('DRIVER')")
class OfferController(
    private val acceptanceService: RideAcceptanceService
) {

    /** Trả về lời mời còn hiệu lực của tài xế đang đăng nhập. Dữ liệu trả về là `null` nếu chưa có lời mời. */
    @GetMapping("/pending")
    fun pendingOffer(@CurrentUser user: AuthUser): ApiResponse<RideOfferPayload?> =
        ApiResponse.ok(acceptanceService.pendingOffer(user.id))

    /**
     * Nhận lời mời theo mã trong [response] bằng tài khoản tài xế hiện tại.
     * Trả mã lỗi `OFFER_EXPIRED` nếu service không xác nhận được việc nhận chuyến.
     */
    @PostMapping("/{rideId}/accept")
    fun driverAcceptedOffer(
        @PathVariable rideId: Long,
        @CurrentUser user: AuthUser,
        @org.springframework.web.bind.annotation.RequestBody @jakarta.validation.Valid response: OfferResponseRequest
    ): ApiResponse<String> {
        if (!acceptanceService.accept(rideId, user.id, response.offerId)) {
            throw AppException(ErrorCode.OFFER_EXPIRED)
        }
        return ApiResponse.ok("Nhận chuyến thành công")
    }
    /**
     * Từ chối lời mời theo mã trong [response] bằng tài khoản tài xế hiện tại.
     * Trả thành công cả khi lời mời đã được xử lý và không còn gì để từ chối.
     */
    @PostMapping("/{rideId}/reject")
    fun driverRejectedOffer(
        @PathVariable rideId: Long,
        @CurrentUser user: AuthUser,
        @org.springframework.web.bind.annotation.RequestBody @jakarta.validation.Valid response: OfferResponseRequest
    ): ApiResponse<Unit> {
        acceptanceService.reject(rideId, user.id, response.offerId)
        return ApiResponse.ok()
    }
}
