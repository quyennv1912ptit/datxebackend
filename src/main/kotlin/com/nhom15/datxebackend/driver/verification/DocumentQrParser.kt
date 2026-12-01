package com.nhom15.datxebackend.driver.verification

import java.text.Normalizer
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// Trạng thái QR của giấy tờ
enum class DocumentQrStatus {
    NOT_FOUND,
    DETECTED_UNREADABLE,
    DECODED_VALID,
    INVALID_FORMAT,
    UNSUPPORTED_FORMAT,
    CONFLICT,
    ENGINE_UNAVAILABLE,
}

// Kết quả quét QR của giấy tờ
data class DocumentQrParseResult(
    val status: DocumentQrStatus,
    val fields: Map<String, Any?> = emptyMap(),
    val missingFields: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
)

// Kết quả đối chiếu chéo OCR với QR
data class DocumentQrCrossValidationSummary(
    val status: String,
    val conflictFields: List<String>,
    val diacriticMismatchFields: List<String>,
    val matchedFields: List<String>,
)

/**
 * Bộ phân tích chuỗi QR cho CCCD 2021, Căn cước 2024 và GPLX PET (nhiều biến thể `;`, `|`, nhiều dòng),
 * đối chiếu chéo dữ liệu QR với OCR và tạo mã băm `HmacSHA256` chống trùng CCCD liên tài khoản.
 */

// Đầu vào là chuỗi QR và OCR, sẽ trả về nội dung trích xuất được từ QR và so khớp nó với OCR

object DocumentQrParser {

    private const val MAX_PAYLOAD_LENGTH = 1024
    // Khai báo các regex
    private val ID12_REGEX = Regex("^[0-9]{12}$")
    private val OLD_ID_REGEX = Regex("^(?:[0-9]{8,12})?$")
    private val GPLX_ID_REGEX = Regex("^(?=.*\\d)[A-Z0-9]{6,20}$")
    private val GPLX_CLASS_REGEX = Regex("^[A-Z0-9]{1,8}$")
    private val ALLOWED_NAME_CHARS = setOf(' ', '-', '\'', '.')
    private val DATE_FORMATTERS = listOf(
        DateTimeFormatter.ofPattern("ddMMuuuu").withResolverStyle(ResolverStyle.STRICT),
        DateTimeFormatter.ofPattern("dd/MM/uuuu").withResolverStyle(ResolverStyle.STRICT),
        DateTimeFormatter.ofPattern("dd-MM-uuuu").withResolverStyle(ResolverStyle.STRICT),
    )

    private data class RawGplxFields(
        val id: String = "",
        val name: String = "",
        val dob: String = "",
        val classes: String = "",
        val expiry: String = "",
        val issueDate: String = "",
        val noExpiry: Boolean = false,
        val errorStatus: DocumentQrStatus? = null,
    )

    /** Chuẩn hóa văn bản về Unicode NFC, cắt khoảng trắng thừa và gộp nhiều dấu cách liên tiếp. */
    fun normalizeText(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFC).trim().replace(Regex("\\s+"), " ")

    /** Parse chuỗi ngày trên QR theo các định dạng `ddMMyyyy`, `dd/MM/yyyy`, `dd-MM-yyyy` (chế độ STRICT). */
    fun parseQrDate(value: String?): LocalDate? {
        val cleaned = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        for (formatter in DATE_FORMATTERS) {
            val parsed = runCatching { LocalDate.parse(cleaned, formatter) }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    /** Chuẩn hóa chuỗi ngày (ISO hoặc định dạng QR) về chuẩn ISO `yyyy-MM-dd`. */
    fun normalizeIsoDate(value: Any?): String? {
        val str = (value as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val iso = runCatching { LocalDate.parse(str) }.getOrNull()
        if (iso != null) return iso.toString()
        return parseQrDate(str)?.toString()
    }

    // Kiểm tra tên có hợp lệ hay không
    private fun validPersonName(name: String): Boolean {
        if (name.isEmpty() || name.length > 150) return false
        if (!name.any { it.isLetter() }) return false
        return name.all { it.isLetter() || it in ALLOWED_NAME_CHARS }
    }

    private fun validateDob(rawDob: String, today: LocalDate): LocalDate? {
        val parsed = parseQrDate(rawDob) ?: return null
        return parsed.takeIf { it.year >= 1900 && !it.isAfter(today) }
    }

    private fun validateIssueDate(rawIssueDate: String, dob: LocalDate?, today: LocalDate): LocalDate? {
        val parsed = parseQrDate(rawIssueDate) ?: return null
        return parsed.takeIf { !it.isAfter(today) && (dob == null || !it.isBefore(dob)) }
    }

    // Chuẩn hóa giới tính
    private fun parseGender(raw: String): String? {
        val normalized = normalizeText(raw).lowercase()
        if (normalized.isEmpty()) return null
        return when (normalized) {
            "nam" -> "MALE"
            "nữ", "nu" -> "FEMALE"
            else -> "__INVALID__"
        }
    }

    /** Điều hướng phân tích chuỗi QR theo slot (`cccd_*` hoặc `gplx_*`). */
    fun parse(
        payload: String?,
        slot: String = "cccd_front",
        today: LocalDate = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh")),
    ): DocumentQrParseResult {
        if (payload.isNullOrBlank()) return DocumentQrParseResult(status = DocumentQrStatus.NOT_FOUND)
        val lowerSlot = slot.lowercase()
        return when {
            lowerSlot.startsWith("gplx") -> parseGplx(payload, today)
            lowerSlot.startsWith("cccd") -> parseCccd(payload, today)
            else -> DocumentQrParseResult(status = DocumentQrStatus.UNSUPPORTED_FORMAT)
        }
    }

    /**
     * Phân tích chuỗi QR định dạng phân tách `|` của CCCD 2021 và Căn cước 2024
     * mà không cứng 7 trường hoặc yêu cầu khoảng cách 14 năm giữa ngày sinh và ngày cấp.
     */
    fun parseCccd(
        payload: String?,
        today: LocalDate = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh")),
    ): DocumentQrParseResult {
        if (payload.isNullOrBlank()) {
            return DocumentQrParseResult(status = DocumentQrStatus.NOT_FOUND)
        }
        val raw = payload.trim()
        if (raw.length > MAX_PAYLOAD_LENGTH) {
            val firstPart = raw.substringBefore('|').trim()
            val looksCccd = raw.contains('|') && ID12_REGEX.matches(firstPart)
            return DocumentQrParseResult(
                status = if (looksCccd) DocumentQrStatus.INVALID_FORMAT else DocumentQrStatus.UNSUPPORTED_FORMAT,
            )
        }

        val parts = raw.split('|').map(::normalizeText)
        if (parts.size < 5) {
            val isTruncatedCccd = parts.size >= 2 && ID12_REGEX.matches(parts[0])
            return DocumentQrParseResult(
                status = if (isTruncatedCccd) DocumentQrStatus.INVALID_FORMAT else DocumentQrStatus.UNSUPPORTED_FORMAT,
            )
        }
        if (parts.size > 12) {
            return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
        }

        val idNumber = parts[0]
        if (!ID12_REGEX.matches(idNumber)) {
            return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
        }

        val rawName: String
        val rawDob: String
        val rawGender: String
        val rawAddress: String
        val rawIssue: String

        when {
            // CCCD | CMND cũ | Tên | Ngày sinh | Giới tính | Địa chỉ | Ngày cấp
            parts.size >= 7 && (parts[1].isEmpty() || OLD_ID_REGEX.matches(parts[1])) -> {
                rawName = parts[2]
                rawDob = parts[3]
                rawGender = parts[4]
                rawAddress = parts[5]
                rawIssue = parts[6]
            }
            // CCCD | CMND cũ | Tên | Ngày sinh | Giới tính | Địa chỉ ; không có ngày cấp
            parts.size == 6 && (parts[1].isEmpty() || OLD_ID_REGEX.matches(parts[1])) &&
                (parts[3].isEmpty() || parseQrDate(parts[3]) != null) -> {
                rawName = parts[2]
                rawDob = parts[3]
                rawGender = parts[4]
                rawAddress = parts[5]
                rawIssue = ""
            }
            // CCCD | Tên | Ngày sinh | Giới tính | Địa chỉ [| Ngày cấp]
            !parts[1].all { it.isDigit() } && (parts[2].isEmpty() || parseQrDate(parts[2]) != null) -> {
                rawName = parts[1]
                rawDob = parts[2]
                rawGender = parts[3]
                rawAddress = parts[4]
                rawIssue = if (parts.size > 5) parts[5] else ""
            }
            else -> return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
        }

        val fields = linkedMapOf<String, Any?>("id_number" to idNumber)
        val missing = mutableListOf<String>()

        if (rawName.isNotEmpty()) {
            if (!validPersonName(rawName)) {
                return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
            }
            fields["full_name"] = rawName
        } else {
            missing.add("full_name")
        }

        val parsedDob = if (rawDob.isNotEmpty()) {
            validateDob(rawDob, today) ?: return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
        } else {
            missing.add("dob")
            null
        }
        if (parsedDob != null) {
            fields["dob"] = parsedDob.toString()
        }

        if (!fields.containsKey("full_name") && !fields.containsKey("dob")) {
            return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
        }

        if (rawGender.isNotEmpty()) {
            val gender = parseGender(rawGender)
            if (gender == "__INVALID__" || gender == null) {
                return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
            }
            fields["gender"] = gender
        } else {
            missing.add("gender")
        }

        if (rawAddress.isNotEmpty()) {
            if (rawAddress.length > 300) {
                return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
            }
            fields["address"] = rawAddress
        } else {
            missing.add("address")
        }

        if (rawIssue.isNotEmpty()) {
            val parsedIssue = validateIssueDate(rawIssue, parsedDob, today)
                ?: return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
            fields["issue_date"] = parsedIssue.toString()
        } else {
            missing.add("issue_date")
        }

        val warnings = if (missing.isNotEmpty()) listOf("QR_PARTIAL_FIELDS") else emptyList()
        return DocumentQrParseResult(
            status = DocumentQrStatus.DECODED_VALID,
            fields = fields,
            missingFields = missing,
            warnings = warnings,
        )
    }

    // Bỏ dấu tiếng Việt giúp so khớp dễ dàng hơn
    private fun foldDiacritics(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace('đ', 'd')
            .replace('Đ', 'D')

    // Chuẩn hóa hạng gplx
    private fun normalizeGplxClasses(raw: String): List<String>? {
        // Tách token theo , ; / , space
        val tokens = normalizeText(raw)
            .split(Regex("[,;/\\s]+"))
            .map { it.trim().uppercase() }
            .filter { it.isNotEmpty() }
            .distinct()
        // Nếu trống hoặc dài quá 20 hoặc có bất kì token nào không khớp regex của hạng gplx thì trả về null
        if (tokens.isEmpty() || tokens.size > 20 || tokens.any { !GPLX_CLASS_REGEX.matches(it) }) {
            return null
        }
        return tokens
    }

    // Chuẩn hóa dạng list sang set, các hạng chuyển sang uppercase, distinct
    private fun classSet(value: Any?): Set<String>? {
        val tokens = when (value) {
            is Collection<*> -> value.mapNotNull { (it as? String)?.trim()?.uppercase()?.takeIf { s -> s.isNotEmpty() } }
            is String -> value.split(Regex("[,;/\\s]+")).map { it.trim().uppercase() }.filter { it.isNotEmpty() }
            else -> emptyList()
        }
        return tokens.takeIf { it.isNotEmpty() }?.toSet()
    }

    // Tách các phần của gplx khi quét bằng mã qr
    private fun extractGplxSemicolon(raw: String): RawGplxFields {
        val lines = raw.lines().map(String::trim).filter(String::isNotEmpty)
        // Tách theo dấu ;
        val parts = lines.first().split(';').map(::normalizeText)
        /*
         *parts:
         * Số gplx
         * Họ tên
         * Ngày sinh
         * Hạng bằng
         * Ngày cấp
         * Ngày hết hạn
         * Cn quan cấp
         *
         * line còn chứa 1 dòng nữa là đường link tra cứu http/https
         *  */
        if (parts.size != 7 || parts.any(String::isBlank) ||
            lines.drop(1).any { !it.startsWith("https://", ignoreCase = true) && !it.startsWith("http://", ignoreCase = true) }
        ) {
            return RawGplxFields(errorStatus = DocumentQrStatus.INVALID_FORMAT)
        }
        val noExpiry = foldDiacritics(parts[5]).lowercase() == "khong thoi han"
        return RawGplxFields(
            id = parts[0].uppercase(),
            name = parts[1],
            dob = parts[2],
            classes = parts[3],
            issueDate = parts[4],
            expiry = if (noExpiry) "" else parts[5],
            noExpiry = noExpiry,
        )
    }

    // Đọc dữ liệu một cách mềm dẻo với các định dạng khác nhau có độ dài từ 4 đến 10
    // 010123456789|NGUYỄN VĂN A|19/12/2006|A1|01/06/2024|01/06/2034
    // NGUYỄN VĂN A|19/12/2006|A1|01/06/2024|01/06/2034
    //
    private fun extractGplxPipe(raw: String): RawGplxFields {
        val parts = raw.split('|').map(::normalizeText)
        if (parts.size < 4) {
            return RawGplxFields(errorStatus = DocumentQrStatus.UNSUPPORTED_FORMAT)
        }
        if (parts.size > 10) {
            return RawGplxFields(errorStatus = DocumentQrStatus.INVALID_FORMAT)
        }
        // Bỏ qua trường ngày cấp
        // Nếu định dạng là bắt đầu bằng số gplx thì bỏ qua 4
        // Nếu không số gplx thì bỏ qua 3
        // Nếu trường ngày hết hạn mà parse được theo format ngày thì lấy, không thì để rỗng
        return if (parts[0].isNotEmpty() && GPLX_ID_REGEX.matches(parts[0].uppercase())) {
            RawGplxFields(
                id = parts[0].uppercase(),
                name = parts[1],
                dob = parts[2],
                classes = parts[3],
                expiry = if (parts.size >= 6 && parseQrDate(parts[5]) != null) parts[5] else "",
            )
        } else {
            RawGplxFields(
                name = parts[0],
                dob = parts[1],
                classes = parts[2],
                expiry = if (parts.size >= 5 && parseQrDate(parts[4]) != null) parts[4] else "",
            )
        }
    }

    // Trích xuất dữ liệu dạng nhiều dòng
    private fun extractGplxMultiline(raw: String): RawGplxFields {
        val lines = raw.lines().map(::normalizeText).filter { it.isNotEmpty() }
        if (lines.size < 3) {
            return RawGplxFields(errorStatus = DocumentQrStatus.UNSUPPORTED_FORMAT)
        }
        var rawId = ""
        var rawName = ""
        var rawDob = ""
        var rawClasses = ""
        var rawExpiry = ""
        var labeled = false
        val unlabeled = mutableListOf<String>()

        for (line in lines) {
            // nếu dòng ở dạng labeled key: value
            if (':' in line) {
                val splitIdx = line.indexOf(':')
                val label = foldDiacritics(normalizeText(line.substring(0, splitIdx))).lowercase()
                val value = normalizeText(line.substring(splitIdx + 1))
                when {
                    "so gplx" in label || "so giay phep" in label || "ma so" in label -> {
                        labeled = true
                        rawId = value.uppercase()
                    }
                    "ho ten" in label || "ho va ten" in label || label == "ten" -> {
                        labeled = true
                        rawName = value
                    }
                    "ngay sinh" in label || "sinh" in label -> {
                        labeled = true
                        rawDob = value
                    }
                    "hang" in label -> {
                        labeled = true
                        rawClasses = value
                    }
                    "het han" in label || "gia tri den" in label || "co gia tri" in label -> {
                        labeled = true
                        rawExpiry = value
                    }
                    "noi cap" in label || "co quan cap" in label || "don vi cap" in label -> {
                        labeled = true
                    }
                    else -> unlabeled.add(line)
                }
            } else {
                unlabeled.add(line)
            }
        }

        // Nếu ở dạng không có label, chỉ có value thì điền dần vào các trường
        if (!labeled) {
            if (unlabeled.size >= 4 && GPLX_ID_REGEX.matches(unlabeled[0].uppercase())) {
                rawId = unlabeled[0].uppercase()
                rawName = unlabeled[1]
                rawDob = unlabeled[2]
                rawClasses = unlabeled[3]
            } else if (unlabeled.size >= 3) {
                rawName = unlabeled[0]
                rawDob = unlabeled[1]
                rawClasses = unlabeled[2]
            }
        }

        return RawGplxFields(
            id = rawId,
            name = rawName,
            dob = rawDob,
            classes = rawClasses,
            expiry = rawExpiry,
        )
    }

    /** Phân tích chuỗi QR của GPLX PET (hỗ trợ định dạng `;`, `|` và nhiều dòng có/không có nhãn; từ chối URL thuần). */
    fun parseGplx(
        payload: String?,
        today: LocalDate = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh")),
    ): DocumentQrParseResult {
        if (payload.isNullOrBlank()) {
            return DocumentQrParseResult(status = DocumentQrStatus.NOT_FOUND)
        }
        val raw = payload.trim()
        val lower = raw.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return DocumentQrParseResult(status = DocumentQrStatus.UNSUPPORTED_FORMAT)
        }
        if (raw.length > MAX_PAYLOAD_LENGTH) {
            return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
        }

        val firstLine = raw.lineSequence().first()
        // Thử trích xuất theo từng dạng
        val extracted = when {
            ';' in firstLine && '|' !in firstLine -> extractGplxSemicolon(raw)
            '|' in raw -> extractGplxPipe(raw)
            '\n' in raw || '\r' in raw -> extractGplxMultiline(raw)
            else -> return DocumentQrParseResult(status = DocumentQrStatus.UNSUPPORTED_FORMAT)
        }
        extracted.errorStatus?.let { return DocumentQrParseResult(status = it) }

        // Các trường đã có và chưa có sau khi trích xuất xong
        val fields = linkedMapOf<String, Any?>()
        val missing = mutableListOf<String>()

        if (extracted.id.isNotEmpty()) {
            if (!GPLX_ID_REGEX.matches(extracted.id)) {
                return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
            }
            fields["id_number"] = extracted.id
        } else {
            missing.add("id_number")
        }

        if (extracted.name.isNotEmpty()) {
            if (!validPersonName(extracted.name)) {
                return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
            }
            fields["full_name"] = extracted.name
        } else {
            missing.add("full_name")
        }

        val parsedDob = if (extracted.dob.isNotEmpty()) {
            validateDob(extracted.dob, today) ?: return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
        } else {
            missing.add("dob")
            null
        }
        if (parsedDob != null) {
            fields["dob"] = parsedDob.toString()
        }

        if (extracted.classes.isNotEmpty()) {
            val classes = normalizeGplxClasses(extracted.classes)
                ?: return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
            fields["vehicle_class"] = classes
        } else {
            missing.add("vehicle_class")
        }

        val parsedIssueDate = if (extracted.issueDate.isNotEmpty()) {
            validateIssueDate(extracted.issueDate, parsedDob, today)
                ?: return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
        } else {
            null
        }
        if (parsedIssueDate != null) {
            fields["issue_date"] = parsedIssueDate.toString()
        }

        if (extracted.noExpiry) {
            fields["expiry"] = mapOf("no_expiry" to true, "expiry_date" to null)
        } else if (extracted.expiry.isNotEmpty()) {
            val parsedExpiry = parseQrDate(extracted.expiry)
                ?: return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
            if (parsedIssueDate != null && parsedExpiry.isBefore(parsedIssueDate)) {
                return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
            }
            fields["expiry"] = parsedExpiry.toString()
        }

        if (!fields.containsKey("full_name") ||
            (!fields.containsKey("dob") && !fields.containsKey("vehicle_class") && !fields.containsKey("id_number"))
        ) {
            return DocumentQrParseResult(status = DocumentQrStatus.INVALID_FORMAT)
        }

        val warnings = if (missing.isNotEmpty()) listOf("QR_PARTIAL_FIELDS") else emptyList()

        return DocumentQrParseResult(
            status = DocumentQrStatus.DECODED_VALID,
            fields = fields,
            missingFields = missing,
            warnings = warnings,
        )
    }

    /** Đối chiếu chéo 6 trường giữa QR và OCR, phân biệt lệch dấu tiếng Việt với lệch tên hoàn toàn. */
    fun compareQrAndOcr(
        qrFields: Map<String, Any?>,
        ocrFields: Map<String, Any?>,
    ): DocumentQrCrossValidationSummary {
        val conflicts = mutableListOf<String>()
        val diacriticMismatches = mutableListOf<String>()
        val matched = mutableListOf<String>()

        val qId = (qrFields["id_number"] as? String)?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        val oId = (ocrFields["id_number"] as? String)?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        if (qId != null && oId != null) {
            if (qId == oId) matched.add("id_number") else conflicts.add("id_number")
        }

        val qDob = normalizeIsoDate(qrFields["dob"])
        val oDob = normalizeIsoDate(ocrFields["dob"])
        if (qDob != null && oDob != null) {
            if (qDob == oDob) matched.add("dob") else conflicts.add("dob")
        }

        val qName = (qrFields["full_name"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val oName = (ocrFields["full_name"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        if (qName != null && oName != null) {
            when (DriverVerificationWarnings.nameComparison(qName, oName)) {
                "EXACT_MATCH" -> matched.add("full_name")
                "DIACRITIC_MISMATCH" -> {
                    conflicts.add("full_name")
                    diacriticMismatches.add("full_name")
                }
                "NAME_MISMATCH" -> conflicts.add("full_name")
            }
        }

        val qClasses = classSet(qrFields["vehicle_class"])
        val oClasses = classSet(ocrFields["vehicle_class"])
        if (qClasses != null && oClasses != null) {
            if (qClasses == oClasses) matched.add("vehicle_class") else conflicts.add("vehicle_class")
        }

        val qGender = (qrFields["gender"] as? String)?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        val oGender = (ocrFields["gender"] as? String)?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        if (qGender != null && oGender != null) {
            if (qGender == oGender) matched.add("gender") else conflicts.add("gender")
        }

        val qIssue = normalizeIsoDate(qrFields["issue_date"])
        val oIssue = normalizeIsoDate(ocrFields["issue_date"])
        if (qIssue != null && oIssue != null) {
            if (qIssue == oIssue) matched.add("issue_date") else conflicts.add("issue_date")
        }

        val status = when {
            // Có từ 1 xung đột -> CÒNLICT
            conflicts.isNotEmpty() -> "CONFLICT"
            // Nếu cả 4 trường không xung đột và có ít nhất 1 trường match -> MATCHED
            matched.any { it in setOf("id_number", "full_name", "dob", "vehicle_class") } -> "MATCHED"
            // Không đủ điều kiện để kết luận, ví dụ thiếu nhiều trường
            else -> "INSUFFICIENT_EVIDENCE"
        }
        return DocumentQrCrossValidationSummary(
            status = status,
            conflictFields = conflicts,
            diacriticMismatchFields = diacriticMismatches,
            matchedFields = matched,
        )
    }

    /** Tính mã băm `HmacSHA256` dạng hex dùng để tra cứu trùng lặp số CCCD mà không lộ plaintext. */
    fun computeLookupHmac(value: String, secretKey: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secretKey, "HmacSHA256"))
        return mac.doFinal(value.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
