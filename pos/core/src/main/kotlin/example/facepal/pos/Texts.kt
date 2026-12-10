package example.facepal.pos

import java.util.Locale

/** The till's words in English and Arabic: screens and slips use the same ones. */
object Texts {
    private val en =
        mapOf(
            "key" to "FacePal",
            "tap_or_scan" to "Tap or scan to pay with FacePal",
            "sent_to_phone" to "Sent to %s. Open the notification and look.",
            "phone_prompt" to "Customer's mobile number",
            "cancel" to "Cancel",
            "slip" to "Print slip",
            "refund" to "Refund",
            "APPROVED" to "Approved",
            "DECLINED" to "Declined",
            "USE_ANOTHER_METHOD" to "Use another method",
            "PENDING" to "Pending: the bank is checking this payment",
            "CANCELLED" to "Cancelled",
            "EXPIRED" to "Expired: start again",
            "APPROVED_hint" to "Hand over the goods.",
            "DECLINED_hint" to "Ask for another way to pay.",
            "USE_ANOTHER_METHOD_hint" to "FacePal cannot take this payment now. Ask for another way to pay.",
            "PENDING_hint" to "Do not hand over the goods yet. The slip shows the request; the result reaches your statement.",
            "CANCELLED_hint" to "Nothing was charged.",
            "EXPIRED_hint" to "Nothing was charged. Start the sale again.",
            "slip_sale" to "FacePal sale",
            "slip_refund" to "FacePal refund",
            "slip_terminal" to "Terminal",
            "slip_amount" to "Amount",
            "slip_result" to "Result",
            "slip_order" to "Order",
            "slip_request" to "Request",
            "slip_payment" to "Payment",
            "slip_reference" to "iBURAQ ref",
            "slip_refund_id" to "Refund",
            "slip_refund_status" to "Status",
            "slip_footer" to "Approved with a look. Keep this slip.",
            "slip_footer_other" to "Keep this slip.",
            "PENDING_refund" to "Refund sent: money returns in seconds",
            "COMPLETED_refund" to "Refund completed",
            "FAILED_refund" to "Refund failed",
        )
    private val ar =
        mapOf(
            "key" to "فيس بال",
            "tap_or_scan" to "المس أو امسح للدفع عبر فيس بال",
            "sent_to_phone" to "أُرسل إلى %s. افتح الإشعار وانظر إلى الهاتف.",
            "phone_prompt" to "رقم جوال الزبون",
            "cancel" to "إلغاء",
            "slip" to "طباعة الإيصال",
            "refund" to "استرداد",
            "APPROVED" to "تمت الموافقة",
            "DECLINED" to "مرفوضة",
            "USE_ANOTHER_METHOD" to "استخدم طريقة دفع أخرى",
            "PENDING" to "قيد الانتظار: البنك يراجع هذه الدفعة",
            "CANCELLED" to "أُلغيت",
            "EXPIRED" to "انتهت المهلة: ابدأ من جديد",
            "APPROVED_hint" to "سلّم البضاعة.",
            "DECLINED_hint" to "اطلب طريقة دفع أخرى.",
            "USE_ANOTHER_METHOD_hint" to "لا يمكن لفيس بال إتمام هذه الدفعة الآن. اطلب طريقة دفع أخرى.",
            "PENDING_hint" to "لا تسلّم البضاعة بعد. الإيصال يبيّن الطلب، والنتيجة تصل إلى كشف حسابك.",
            "CANCELLED_hint" to "لم يُخصم شيء.",
            "EXPIRED_hint" to "لم يُخصم شيء. ابدأ البيع من جديد.",
            "slip_sale" to "بيع عبر فيس بال",
            "slip_refund" to "استرداد عبر فيس بال",
            "slip_terminal" to "الجهاز",
            "slip_amount" to "المبلغ",
            "slip_result" to "النتيجة",
            "slip_order" to "الطلب",
            "slip_request" to "رقم الطلب",
            "slip_payment" to "رقم الدفعة",
            "slip_reference" to "مرجع براق",
            "slip_refund_id" to "رقم الاسترداد",
            "slip_refund_status" to "الحالة",
            "slip_footer" to "تمت الموافقة بنظرة. احتفظ بهذا الإيصال.",
            "slip_footer_other" to "احتفظ بهذا الإيصال.",
            "PENDING_refund" to "أُرسل الاسترداد: يعود المال خلال ثوانٍ",
            "COMPLETED_refund" to "اكتمل الاسترداد",
            "FAILED_refund" to "فشل الاسترداد",
        )

    val keys: Set<String> get() = en.keys

    fun arabicKeys(): Set<String> = ar.keys

    operator fun get(key: String, locale: Locale): String {
        val table = if (locale.language == "ar") ar else en
        return table[key] ?: en[key] ?: error("no text $key")
    }

    fun title(o: Outcome, locale: Locale) = get(o.name, locale)

    fun hint(o: Outcome, locale: Locale) = get("${o.name}_hint", locale)
}
