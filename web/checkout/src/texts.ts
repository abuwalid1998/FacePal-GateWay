// checkout.js words in English and Arabic. Every key has both (tested).

export type Lang = "en" | "ar";

export const TEXTS = {
  en: {
    button: "Pay with FacePal",
    preparing: "Preparing your payment…",
    scan: "Scan with your bank app or phone camera, then look at your phone.",
    open: "Open your bank app to approve with a look.",
    openButton: "Open bank app",
    showQr: "Show QR code instead",
    qrLabel: "QR code for this FacePal payment",
    timeLeft: "Time left: {s} s",
    pending: "Your bank is checking this payment.",
    APPROVED: "Paid. Thank you.",
    DECLINED: "Payment declined. Try another way to pay.",
    USE_ANOTHER_METHOD: "FacePal cannot take this payment now. Try another way to pay.",
    CANCELLED: "Payment cancelled. Nothing was charged.",
    EXPIRED: "This request expired. Nothing was charged.",
    unavailable: "FacePal is not available right now. Try another way to pay.",
    retry: "Try again",
    close: "Close",
  },
  ar: {
    button: "ادفع عبر فيس بال",
    preparing: "جارٍ تجهيز الدفعة…",
    scan: "امسح الرمز بتطبيق بنكك أو بكاميرا الهاتف، ثم انظر إلى هاتفك.",
    open: "افتح تطبيق بنكك للموافقة بنظرة.",
    openButton: "افتح تطبيق البنك",
    showQr: "اعرض رمز QR بدلاً من ذلك",
    qrLabel: "رمز QR لهذه الدفعة عبر فيس بال",
    timeLeft: "الوقت المتبقي: {s} ث",
    pending: "بنكك يراجع هذه الدفعة.",
    APPROVED: "تم الدفع. شكراً لك.",
    DECLINED: "رُفضت الدفعة. جرّب طريقة دفع أخرى.",
    USE_ANOTHER_METHOD: "لا يمكن لفيس بال إتمام هذه الدفعة الآن. جرّب طريقة دفع أخرى.",
    CANCELLED: "أُلغيت الدفعة. لم يُخصم شيء.",
    EXPIRED: "انتهت مهلة الطلب. لم يُخصم شيء.",
    unavailable: "فيس بال غير متاح الآن. جرّب طريقة دفع أخرى.",
    retry: "حاول مجدداً",
    close: "إغلاق",
  },
} as const;

export type TextKey = keyof (typeof TEXTS)["en"];

export function t(lang: Lang, key: TextKey, vars: Record<string, string> = {}): string {
  return TEXTS[lang][key].replace(/\{(\w+)\}/g, (_, k: string) => vars[k] ?? "");
}

/** `ILS 120.00`, or Arabic-Indic digits with the Arabic decimal mark. */
export function money(lang: Lang, amount: string, currency: string): string {
  if (lang !== "ar") return `${currency} ${amount}`;
  return `${amount.replace(".", "٫").replace(/[0-9]/g, (d) => String.fromCharCode(0x0660 + Number(d)))} ${currency}`;
}

export function digits(lang: Lang, s: string): string {
  return lang === "ar" ? s.replace(/[0-9]/g, (d) => String.fromCharCode(0x0660 + Number(d))) : s;
}
