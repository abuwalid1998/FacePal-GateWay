package example.facepal.dashboardbff.notify

/**
 * The fixed words of a message to the bank's relay (NT-02, CM-01: English and Arabic). Only the
 * object's ID is filled in: never an amount, a customer identifier or text a person wrote.
 */
object Texts {
    private val TEXTS: Map<String, Pair<String, String>> =
        mapOf(
            "action.pending" to ("Action {id} waits for your approval." to "الإجراء {id} بانتظار موافقتك."),
            "action.returned" to ("Your action {id} was sent back to you." to "أُعيد إليك الإجراء {id}."),
            "action.rejected" to ("Your action {id} was rejected." to "رُفض الإجراء {id}."),
            "action.expired" to ("Your action {id} expired before anyone approved it." to "انتهت مهلة الإجراء {id} قبل الموافقة عليه."),
            "action.done" to ("Your action {id} is done." to "اكتمل الإجراء {id}."),
            "action.failed" to ("Your action {id} failed." to "فشل الإجراء {id}."),
            "report.ready" to ("Your report run {id} is ready." to "التقرير {id} جاهز."),
            "report.scheduled" to ("The scheduled report {id} is ready to open." to "التقرير المجدول {id} جاهز للاطلاع عليه."),
            "report.schedule_failed" to ("Your scheduled report {id} did not run this time." to "لم يعمل تقريرك المجدول {id} هذه المرة."),
            "report.schedule_stopped" to
                ("Your scheduled report {id} has stopped: your access changed." to "توقف تقريرك المجدول {id}: تغيّرت صلاحياتك."),
            "report.not_delivered" to
                ("The report {id} could not be sent to the bank's file server." to "تعذّر إرسال التقرير {id} إلى خادم ملفات البنك."),
            "report.needs_approval" to
                (
                    "The report {id} is too large to send by itself: ask for approval, then download it." to
                        "التقرير {id} أكبر من أن يُرسل تلقائيًا: اطلب الموافقة ثم نزّله."
                    ),
            "views.over_limit" to
                (
                    "User {id} has opened more unmasked customer data today than the bank's limit." to
                        "اطّلع المستخدم {id} اليوم على بيانات عملاء غير محجوبة أكثر من حد البنك."
                    ),
            "fraud_alert.new" to ("New fraud alert {id}." to "تنبيه احتيال جديد {id}."),
            "fraud_alert.escalated" to
                (
                    "Fraud alert {id} was escalated to you: nobody acknowledged it in time." to
                        "صُعّد إليك تنبيه الاحتيال {id}: لم يستلمه أحد في الوقت المحدد."
                    ),
            "exception.raised" to ("Exception {id} needs attention." to "الاستثناء {id} يحتاج إلى معالجة."),
            "exception.escalated" to
                (
                    "Exception {id} was escalated to you: nobody acknowledged it in time." to
                        "صُعّد إليك الاستثناء {id}: لم يستلمه أحد في الوقت المحدد."
                    ),
            "hold.raised" to ("Payment {id} is held and waits for your decision." to "الدفعة {id} محجوزة بانتظار قرارك."),
            "hold.escalated" to
                (
                    "Payment {id} is still held and nobody has acknowledged it." to
                        "الدفعة {id} ما زالت محجوزة ولم يستلمها أحد."
                    ),
            "certificate.days_30" to ("The certificate of {id} expires within 30 days." to "تنتهي شهادة {id} خلال 30 يومًا."),
            "certificate.days_14" to ("The certificate of {id} expires within 14 days." to "تنتهي شهادة {id} خلال 14 يومًا."),
            "certificate.days_7" to ("The certificate of {id} expires within 7 days." to "تنتهي شهادة {id} خلال 7 أيام."),
            "certificate.escalated" to
                (
                    "The certificate of {id} is about to expire and nobody has acknowledged it." to
                        "شهادة {id} على وشك الانتهاء ولم يستلم التنبيه أحد."
                    ),
            "reference.days_30" to
                ("A key the bank uses expires within 30 days: {id}." to "ينتهي خلال 30 يومًا مفتاح يستخدمه البنك: {id}."),
            "reference.days_14" to
                ("A key the bank uses expires within 14 days: {id}." to "ينتهي خلال 14 يومًا مفتاح يستخدمه البنك: {id}."),
            "reference.days_7" to ("A key the bank uses expires within 7 days: {id}." to "ينتهي خلال 7 أيام مفتاح يستخدمه البنك: {id}."),
            "reference.escalated" to
                (
                    "A key the bank uses is about to expire and nobody has acknowledged it: {id}." to
                        "مفتاح يستخدمه البنك على وشك الانتهاء ولم يستلم التنبيه أحد: {id}."
                    ),
            "integration.down" to ("{id} is down." to "الخدمة {id} متوقفة."),
            "integration.escalated" to
                ("{id} is still down and nobody has acknowledged it." to "الخدمة {id} ما زالت متوقفة ولم يستلمها أحد."),
        )

    fun subject(language: String): String = if (language == "ar") "لوحة FacePal" else "FacePal dashboard"

    fun text(code: String, language: String, objectId: String): String {
        val (en, ar) = TEXTS[code] ?: ("{id}" to "{id}")
        return (if (language == "ar") ar else en).replace("{id}", objectId)
    }

    val codes: Set<String> get() = TEXTS.keys
}
