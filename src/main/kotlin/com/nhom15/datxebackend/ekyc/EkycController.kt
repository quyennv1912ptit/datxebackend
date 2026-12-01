package com.nhom15.datxebackend.ekyc

import com.nhom15.datxebackend.common.api.ApiResponse
import com.nhom15.datxebackend.common.api.ErrorCode
import com.nhom15.datxebackend.common.exception.AppException
import com.nhom15.datxebackend.common.security.AuthUser
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

private const val EXTRACT_WINDOW_MS = 60_000L
private const val EXTRACT_MAX_PER_WINDOW = 12


/**
 * bên server modal
 * 1. Trích xuất giấy tờ (OCR + QR)
    Route: POST /ekyc/documents/{slot}/extract (hoặc thêm query ?ocr_mode=classify_only khi chỉ cần phân loại cccd_back) (EkycClient.kt:83-92)
    {slot} hỗ trợ: cccd_front, cccd_back, gplx_front, gplx_back.
    Input: Dữ liệu ảnh nhị phân trực tiếp (Content-Type: image/jpeg, image/png, image/webp, tối đa 8 MB).
    Output (data): Chứa slot, ocrStatus, candidates (các trường OCR/QR trích xuất được), qr (dữ liệu QR đọc từ ảnh), warnings, conflictFields, fieldStatuses.
* 2. 2. Đánh giá & So khớp khuôn mặt
    Route: POST /ekyc/face/evaluate (EkycClient.kt:148-150)
 */


/**
 * REST Controller cung cấp endpoint gọi OCR trực tiếp (`/api/driver/ekyc/documents/{slot}/extract`).
 * Chỉ kích hoạt khi `app.ekyc.enabled=true`, áp dụng rate-limit 12 lần/60 giây theo từng tài khoản.
 */
@RestController
@RequestMapping("/api/driver/ekyc")
@ConditionalOnProperty(prefix = "app.ekyc", name = ["enabled"], havingValue = "true")
class EkycController(private val client: EkycClient) {
    private val extractAttempts = ConcurrentHashMap<String, ConcurrentLinkedDeque<Long>>()

    /** Nhận ảnh JPEG/PNG/WebP tối đa 8 MB, kiểm tra rate-limit và chuyển sang [EkycClient.extract]. */
    @PostMapping("/documents/{slot}/extract", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasRole('DRIVER')")
    fun extract(
        @PathVariable slot: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ApiResponse<JsonNode> {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        val documentSlot = EkycDocumentSlot.entries.firstOrNull { it.wireName == slot }
            ?: throw AppException(ErrorCode.BAD_REQUEST, "Mặt giấy tờ không được hỗ trợ")
        if (request.contentLengthLong > MAX_IMAGE_BYTES) {
            throw AppException(ErrorCode.EKYC_IMAGE_TOO_LARGE)
        }
        val mediaType = when (request.contentType?.lowercase()) {
            "image/jpeg" -> MediaType.IMAGE_JPEG
            "image/png" -> MediaType.IMAGE_PNG
            "image/webp" -> MediaType.parseMediaType("image/webp")
            else -> throw AppException(ErrorCode.EKYC_INVALID_IMAGE)
        }
        val actor = SecurityContextHolder.getContext().authentication?.principal as? AuthUser
        checkRateLimit(actor?.firebaseUid ?: request.remoteAddr ?: "anonymous")
        return ApiResponse.ok(client.extract(documentSlot, mediaType, request.inputStream))
    }

    /** Giới hạn tần suất gọi theo cửa sổ trượt 60 giây (tối đa 12 lần) trên từng người dùng/IP. */
    private fun checkRateLimit(actorKey: String) {
        val now = System.currentTimeMillis()
        val window = extractAttempts.computeIfAbsent(actorKey) { ConcurrentLinkedDeque() }
        synchronized(window) {
            while (true) {
                val head = window.peekFirst() ?: break
                if (now - head >= EXTRACT_WINDOW_MS) window.pollFirst() else break
            }
            if (window.size >= EXTRACT_MAX_PER_WINDOW) {
                throw AppException(
                    ErrorCode.RATE_LIMITED,
                    "Bạn đã đọc giấy tờ nhiều lần trong thời gian ngắn. Hãy đợi một lát rồi thử lại.",
                )
            }
            window.addLast(now)
        }
    }
}
