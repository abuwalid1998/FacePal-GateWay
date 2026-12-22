// A mocked BFF for browser tests: the built app talks to these answers only.
const at = (ms) => new Date(Date.parse("2027-01-13T08:00:00Z") + ms).toISOString();

export const journey = [
  ["approval.signed", 0, "gateway", "CREATED"],
  ["risk.scored", 0, "gateway", "AUTHORISED"],
  ["payment.submitted_to_bank", 800, "bank", "SUBMITTED"],
  ["bank.accepted", 800, "bank", "SENT"],
  ["iburaq.sent", 800, "iburaq", "SENT"],
  ["iburaq.accepted", 4200, "merchant", "CREDITED"],
  ["merchant.credited", 4200, "settled", "CREDITED"],
].map(([type, ms, station, status], i) => ({ id: `jev_${i}`, type, occurred_at: at(ms), station, status, duration_ms: 0 }));

const payments = [
  ["pay_01JHX4C2Q8", "CREDITED", "87.50", "mer_001", 0],
  ["pay_01JHX4BZ7T", "DECLINED", "1250.00", "mer_002", -60_000],
  ["pay_01JHX4BV1M", "UNKNOWN", "342.10", "mer_001", -120_000],
  ["pay_01JHX4BQ0K", "SENT", "19.99", "mer_017", -125_000],
  ["pay_01JHX4BK6E", "FINAL", "4800.00", "mer_004", -400_000],
].map(([id, status, amount, merchant_id, ms]) => ({ id, end_to_end_id: `E2E${id.slice(-6)}`, status, amount, currency: "ILS", merchant_id, created_at: at(ms) }));

/** The live stream the BFF relays (unnamed SSE frames, LM-01). */
export const liveEvents = [
  ["pay_01JHX4D001", "payment.submitted.to.bank", "bank", "SUBMITTED", "87.50", "mer_001"],
  ["pay_01JHX4D002", "payment.submitted.to.bank", "bank", "SUBMITTED", "19.99", "mer_017"],
  ["pay_01JHX4D003", "iburaq.sent", "iburaq", "SENT", "342.10", "mer_001"],
  ["pay_01JHX4D004", "iburaq.sent", "iburaq", "SENT", "4800.00", "mer_004"],
  ["pay_01JHX4D005", "iburaq.status.unknown", "iburaq", "UNKNOWN", "120.00", "mer_002"],
  ["pay_01JHX4D006", "payment.declined", "risk", "DECLINED", "1250.00", "mer_002", "RISK_CRITICAL"],
  ["pay_01JHX4D007", "payment.declined", "bank", "DECLINED", "64.00", "mer_001", "AM04"],
  ["pay_01JHX4D008", "approval.signed", "gateway", "CREATED", "12.00", "mer_017"],
  ["pay_01JHX4D009", "payment.held", "risk", "HELD", "990.00", "mer_004"],
].map(([payment_id, type, station, status, amount, merchant_id, reason_code], i) => ({
  id: `evt_${i}`,
  type,
  payment_id,
  station,
  status,
  amount,
  currency: "ILS",
  merchant_id,
  ...(reason_code ? { reason_code } : {}),
  occurred_at: at(i * 100),
}));

/** Exceptions relative to now, so countdowns read the same on any day (RS-02). */
const inMinutes = (n) => new Date(Date.now() + n * 60_000).toISOString();
const exceptions = [
  ["ex_01", "EX-02", "pay_01JHX4BZ7T", "OPEN", -25, "1250.00", ["retry_technical_reject", "update_exception"], undefined],
  ["ex_02", "EX-01", "pay_01JHX4BV1M", "IN_PROGRESS", 35, "342.10", ["send_inquiry", "update_exception"], "u_1042"],
  ["ex_03", "EX-08", "pay_01JHX4BK6E", "AWAITING_APPROVAL", 2 * 1440 + 300, "4800.00", ["request_recall", "request_refund", "update_exception", "write_off_exception"], "u_2001"],
  ["ex_04", "EX-07", "pay_01JHX4BQ0K", "OPEN", 1300, "19.99", ["match_reconciliation", "update_exception"], undefined],
].map(([id, type, payment_id, status, due, amount, allowed_actions, owner]) => ({
  id,
  type,
  payment_id,
  status,
  // EX-08 (ADR-0063): what the customer reported.
  ...(type === "EX-08" ? { dispute: { kind: "goods_not_received", channel: "bank_app" } } : {}),
  ...(owner ? { owner } : {}),
  due_at: inMinutes(due),
  raised_at: inMinutes(-90),
  amount,
  currency: "ILS",
  payment_status: type === "EX-02" ? "REJECTED" : "SENT",
  ...(type === "EX-02" ? { payment_reason_code: "AB05" } : {}),
  history: [
    { at: inMinutes(-90), after_status: "OPEN", reason: type === "EX-02" ? "AB05" : "raised" },
    ...(owner ? [{ at: inMinutes(-60), before_status: "OPEN", after_status: "IN_PROGRESS", owner, actor: owner, reason: "taking this one" }] : []),
  ],
  allowed_actions,
}));

const action = (id, kind, target, params, maker_id, may_decide, moves_money = true) => ({
  id,
  action: kind,
  target,
  params,
  reason: "Customer reports the payment twice on the statement",
  maker_id,
  maker_role: "OPS",
  status: "PENDING",
  checkers: ["SUP"],
  moves_money,
  expires_at: inMinutes(600),
  created_at: inMinutes(-12),
  may_decide,
});
const pendingActions = [
  action("act_01", "request_recall", "pay_01JHX4BK6E", { reason_code: "DUPL" }, "u_2001", true),
  action("act_02", "request_recall", "pay_01JHX4BZ7T", { reason_code: "TECH" }, "u_2002", true),
  action("act_03", "request_refund", "pay_01JHX4C2Q8", { amount: "20.00", currency: "ILS" }, "u_2001", true),
  action("act_04", "write_off_exception", "ex_04", {}, "u_1042", false, false),
];

/** The status page (IN-01, ADR-0029): iBURAQ degraded by rejects, the rest operational. */
const integrations = [
  { service: "gateway", state: "OPERATIONAL", since: inMinutes(-600), checked_at: inMinutes(0), last_success_at: inMinutes(0), latency_ms_p95: 84, error_rate: "0.0000", answers: 212 },
  { service: "iburaq", state: "DEGRADED", state_reason: "REJECT_RATE", since: inMinutes(-7), checked_at: inMinutes(0), last_success_at: inMinutes(-1), latency_ms_p95: 3400, error_rate: "0.0714", answers: 42, unknown_count: 1 },
  { service: "connector", state: "OPERATIONAL", since: inMinutes(-1440), checked_at: inMinutes(0), last_success_at: inMinutes(0), latency_ms_p95: 41, error_rate: "0.0000", answers: 10, maintenance: { id: "mw_a1", ends_at: inMinutes(60) } },
];

const maintenanceWindows = {
  items: [
    { id: "mw_b2", service: "iburaq", starts_at: inMinutes(1440), ends_at: inMinutes(1560), state: "SCHEDULED" },
    { id: "mw_a1", service: "connector", starts_at: inMinutes(-30), ends_at: inMinutes(60), state: "ACTIVE" },
    { id: "mw_c3", service: "gateway", starts_at: inMinutes(-3000), ends_at: inMinutes(-2900), cancelled_at: inMinutes(-2950), state: "CANCELLED" },
  ],
  allowed_actions: ["schedule_maintenance", "cancel_maintenance"],
};

const series = Array.from({ length: 12 }, (_, h) => {
  const count = [3, 1, 0, 2, 8, 21, 34, 41, 38, 29, 17, 9][h];
  return { bucket: new Date(Date.parse("2027-01-13T00:00:00Z") + h * 3_600_000).toISOString(), count, value: `${count * 63}.50` };
});

/** A stored report run (ADR-0030): 40 days of RP-01, enough to print over more than one page. */
export const reportRun = {
  id: "rpr_0123456789abcdef01234567",
  report_id: "RP-01",
  from: "2026-12-04",
  to: "2027-01-12",
  time_zone: "Asia/Hebron",
  requested_by: "u_1042",
  requested_name: "Rana Haddad",
  requested_at: "2027-01-13T08:00:00Z",
  row_count: 40,
  sha256: "3a7bd3e2360a3d29eea436fcfb7e44c735d117c42d1c1835420b6b9942dd4f1b",
  regulatory: false,
  keep_until: "2028-02-13T08:00:00Z",
  watermark: "Requested by Rana Haddad (u_1042) at 2027-01-13T08:00:00Z. Confidential: for the bank's staff only.",
  columns: ["date", "funding_source", "currency", "payments", "credited", "failed", "in_progress", "success_rate", "credited_value"],
  rows: Array.from({ length: 40 }, (_, i) => {
    const day = new Date(Date.parse("2026-12-04T00:00:00Z") + i * 86_400_000).toISOString().slice(0, 10);
    const n = 900 + ((i * 37) % 300);
    return [day, "account", "ILS", String(n), String(n - 12), "9", "3", "0.9867", `${n * 61}.50`];
  }),
};

const reportCatalogue = [
  ...["RP-01", "RP-02", "RP-03", "RP-04", "RP-05", "RP-06", "RP-07", "RP-08"].map((id) => ({ id, group: "payments", available: ["RP-01", "RP-03", "RP-04", "RP-05"].includes(id), regulatory: false, columns: reportRun.columns, summable: ["payments", "credited", "credited_value"] })),
  ...["RP-09", "RP-10", "RP-11", "RP-12"].map((id) => ({ id, group: "face", available: false, regulatory: false })),
  { id: "RP-29", group: "regulatory", available: false, regulatory: false },
  { id: "RP-30", group: "platform", available: true, regulatory: false },
];

/** Face checks (FC-01 to FC-06): scores and context only. */
const faceChecks = [
  ["fc_01JHX4C2Q8", "passed", undefined, undefined, 0.97, 0.99, 0.02, "Pixel 9", 0],
  ["fc_01JHX4BZ7T", "failed", "match", "FF-07", 0.41, 0.93, 0.04, "SM-S921B", -60_000],
  ["fc_01JHX4BV1M", "blocked", "capture", "FF-05", undefined, undefined, undefined, "iPhone 15", -120_000],
  ["fc_01JHX4BQ0K", "step_up", undefined, undefined, 0.88, 0.9, 0.1, "Pixel 9", -125_000],
].map(([id, result, failed_step, fraud_type, match, liveness, deepfake, model, ms]) => ({
  id,
  created_at: at(ms),
  payment_id: `pay_${id.slice(3)}`,
  result,
  ...(failed_step ? { failed_step, reason_code: failed_step === "match" ? "EVIDENCE_MATCH_LOW" : "EVIDENCE_CAMERA_NOT_REAL" } : {}),
  ...(fraud_type ? { fraud_type } : {}),
  ...(match === undefined ? {} : { scores: { match, liveness, deepfake, rppg: 0.8 } }),
  rppg_pulse: true,
  camera_integrity: fraud_type === "FF-05" ? "virtual" : "real",
  attestation: "passed",
  device: { model, os_version: "15", rooted: false },
  device_id: "dev_…T0B",
  model_version: "fr-2.3.1",
  sdk_version: "1.4.0",
  durations_ms: { capture: 400, geometry: 120, rppg: 900, deepfake: 210, match: 35, signing: 12 },
}));
const customer = {
  fpid: "fp_01JHX4C9ZD",
  status: "ACTIVE",
  enrolled_at: at(-90 * 86_400_000),
  consent_at: at(-90 * 86_400_000),
  idplus_link: "verified",
  reenrolment_requested_at: at(-86_400_000),
  masked_accounts: ["••••4321"],
  limits: { per_payment: "500.00", per_day: "2000.00", currency: "ILS" },
  limit_caps: { per_payment: "1000.00", per_day: "4000.00", currency: "ILS", iburaq_per_payment: "1000.00", iburaq_per_day: "4000.00" },
  payment_methods: [
    { id: "acc_01", type: "account_token", label: "Current account", masked_reference: "••••4321", is_default: true },
    { id: "acc_02", type: "iburaq_alias", label: "Alias", masked_reference: "••••0599" },
  ],
  blocks: [
    { id: "blk_2", scope: "device", device_id: "dev_01JHX4C9ZE", reason_code: "DEVICE_LOST", reason: "phone stolen", created_at: at(-3_600_000), created_by: "u_1042", active: true },
    { id: "blk_1", scope: "customer", reason_code: "CUSTOMER_REQUEST", reason: "travelling", created_at: at(-40 * 86_400_000), created_by: "u_9", lifted_at: at(-38 * 86_400_000), active: false },
  ],
  devices: [
    {
      id: "dev_01JHX4C9ZF",
      model: "Pixel 9",
      os: "15",
      platform: "android",
      sdk_version: "1.4.0",
      status: "ACTIVE",
      enrolled_at: at(-90 * 86_400_000),
      last_used_at: at(-60_000),
      attestations: [{ at: at(-90 * 86_400_000), type: "android_key", sha256: "3a7bd3e2360a3d29eea436fcfb7e44c735d117c42d1c1835420b6b9942dd4f1b" }],
      face_checks: faceChecks.slice(0, 3),
    },
    { id: "dev_01JHX4C9ZE", model: "iPhone 13", os: "17.1", platform: "ios", sdk_version: "1.3.2", status: "BLOCKED", enrolled_at: at(-200 * 86_400_000), face_checks: [] },
  ],
  masked: false,
  allowed_actions: ["block_customer", "unblock_customer", "change_customer_limits", "force_re_enrolment"],
};
const faceStats = {
  from: at(-86_400_000),
  to: at(0),
  total: 4,
  by_result: { passed: 1, step_up: 1, failed: 1, blocked: 1 },
  by_failed_step: { match: 1, capture: 1 },
  by_fraud_type: { "FF-05": 1, "FF-07": 1 },
  by_device_model: [
    { key: "Pixel 9", total: 2, failed: 0, fraud: 0 },
    { key: "SM-S921B", total: 1, failed: 1, fraud: 1 },
  ],
  by_sdk_version: [{ key: "1.4.0", total: 4, failed: 2, fraud: 2 }],
};

/** Fraud centre (FD-01 to FD-10): service levels relative to now, so the countdowns read the same on any day. */
const fraudAlerts = [
  { id: "fa_01", type: "RISK_CRITICAL", priority: "P1", status: "NEW", payment_id: "pay_01JHX4BZ7T", score: 93, band: "CRITICAL", amount: "1250.00", currency: "ILS", created_at: inMinutes(-2), ack_due_at: inMinutes(3), resolve_due_at: inMinutes(58) },
  { id: "fa_02", type: "RISK_HIGH", priority: "P2", status: "IN_REVIEW", assignee: "u_1042", payment_id: "pay_01JHX4BK6E", score: 74, band: "HIGH", created_at: inMinutes(-20), acknowledged_at: inMinutes(-10), ack_due_at: inMinutes(-5), resolve_due_at: inMinutes(-1) },
  { id: "fa_03", type: "WATCHLIST_HIT", priority: "P2", status: "CLOSED_GENUINE", watchlist_kind: "device", created_at: inMinutes(-300), closed_at: inMinutes(-200) },
];
const fraudCase = {
  id: "fcs_01",
  status: "INVESTIGATING",
  title: "Card testing at mer_017",
  payment_ids: ["pay_01JHX4BZ7T", "pay_01JHX4BK6E"],
  parties: { fpids: ["fpid_…X9Q"], device_ids: ["dev_…T0B"], merchant_ids: ["mer_017"] },
  created_at: inMinutes(-120),
  created_by: "u_1042",
  entries: [
    { id: "fce_1", kind: "created", at: inMinutes(-120), actor: "u_1042" },
    { id: "fce_2", kind: "task", at: inMinutes(-100), actor: "u_1042", text: "Call the customer", task_id: "fce_2" },
    { id: "fce_3", kind: "evidence", at: inMinutes(-90), actor: "u_1042", evidence: { name: "statement.pdf", reference: "DMS-4471", sha256: "3a7bd3e2360a3d29eea436fcfb7e44c735d117c42d1c1835420b6b9942dd4f1b" } },
    { id: "fce_4", kind: "note", at: inMinutes(-80), actor: "u_1042", text: "Customer says the phone was lost on Monday." },
  ],
  allowed_actions: ["update_fraud_case", "add_case_entry", "refer_case_to_compliance", "close_case_as_fraud", "block_customer", "request_recall", "suspend_merchant"],
};

// Merchants (ME-01, ME-02): the month's lines are the merchant statement's.
const merchantLine = (merchant_id, over = {}) => ({
  merchant_id,
  currency: "ILS",
  payments: 412,
  payment_value: "48210.50",
  refunds: 6,
  refund_value: "730.00",
  fees: "385.68",
  net: "47094.82",
  refund_rate: "0.0146",
  risk_level: "low",
  ...over,
});
const merchants = {
  month: "2027-01",
  generated_at: at(-3 * 3_600_000),
  activity_available: true,
  items: [
    { id: "mer_001", name: "Bakery Al-Quds", masked_account: "…4321", category_code: "5462", fee_plan: "standard", status: "ACTIVE", onboarded_at: at(-200 * 86_400_000), terminals: 3, activity: [merchantLine("mer_001")], risk_level: "low" },
    {
      id: "mer_004",
      name: "Nablus Electronics",
      masked_account: "…7788",
      category_code: "5732",
      fee_plan: "standard",
      status: "SUSPENDED",
      terminals: 2,
      activity: [merchantLine("mer_004", { payments: 20, payment_value: "9900.00", refunds: 2, refund_value: "1200.00", fees: "79.20", net: "8620.80", refund_rate: "0.1000", risk_level: "high" })],
      risk_level: "high",
    },
    { id: "mer_002", name: "Pharmacy Jenin", masked_account: "…5501", category_code: "5912", fee_plan: "reduced", status: "ACTIVE", terminals: 1 },
  ],
  totals: [{ currency: "ILS", payments: 432, payment_value: "58110.50", refunds: 8, refund_value: "1930.00", fees: "464.88", net: "55715.62" }],
  next_cursor: null,
};
const merchant = {
  ...merchants.items[0],
  month: "2027-01",
  generated_at: merchants.generated_at,
  activity_available: true,
  suspensions: [{ id: "sus_0", merchant_id: "mer_001", reason: "refund spike", created_at: at(-60 * 86_400_000), created_by: "u_1042", approved_by: "u_2001", lifted_at: at(-58 * 86_400_000), lifted_by: "u_2001" }],
  payment_counts: { CREDITED: 398, DECLINED: 9, CANCELLED: 5 },
  recent_refunds: [{ refund_id: "ref_1", payment_id: "pay_01JHX4C2Q8", amount: "120.00", currency: "ILS", status: "REFUNDED", created_at: at(-86_400_000) }],
  fraud_alerts: [{ id: "fa_01", type: "RISK_HIGH", priority: "P2", status: "NEW", payment_id: "pay_01JHX4BZ7T", created_at: at(-3_600_000), merchant_id: "mer_001" }],
  allowed_actions: ["suspend_merchant"],
};
const merchantPayments = [
  { request_id: "prq_01", payment_id: "pay_01JHX4C2Q8", terminal_id: "term_001_01", amount: "87.50", currency: "ILS", status: "CREDITED", created_at: at(-600_000) },
  { request_id: "prq_02", terminal_id: "term_001_02", amount: "40.00", currency: "ILS", status: "CANCELLED", reason_code: "MERCHANT_SUSPENDED", created_at: at(-900_000) },
];

const adminUsers = {
  items: [
    {
      id: "0f8e5c1a-3b2d-4c6e-9a7f-1d2e3f4a5b6c",
      username: "rana.h",
      name: "Rana Haddad",
      enabled: true,
      created_at: at(-40 * 86_400_000),
      roles: [
        { role: "OPS", source: "directory" },
        { role: "SUP", source: "dashboard" },
      ],
      self: true,
    },
    { id: "7a6b5c4d-3e2f-4a1b-8c9d-0e1f2a3b4c5d", username: "omar.k", name: "Omar Khalil", enabled: false, created_at: at(-90 * 86_400_000), roles: [{ role: "CSA", source: "directory" }], self: false },
    { id: "2b3c4d5e-6f7a-4b8c-9d0e-1f2a3b4c5d6e", username: "lina.s", name: "Lina Saleh", enabled: true, roles: [{ role: "ADM", source: "directory" }], self: false },
  ],
  allowed_actions: ["change_user_roles", "disable_user", "enable_user"],
};

const auditEntries = {
  items: [
    { position: 214, id: "aud_214", at: inMinutes(-2), user_id: "u_1042", roles: "OPS", event: "payment.view", object: "pay_01JHX4C2Q8", outcome: "OK", unmasked: true, client_ip: "203.0.113.7" },
    { position: 213, id: "aud_213", at: inMinutes(-9), user_id: "u_7", roles: "ADM", event: "action.proposed", object: "act_9c1d", outcome: "PENDING", unmasked: false, trace_id: "4bf92f3577b34da6a3ce929d0e0e4736" },
    { position: 212, id: "aud_212", at: inMinutes(-20), user_id: "system", roles: "", event: "user.roles", object: "0f8e5c1a:OPS>OPS,SUP", outcome: "CHANGED", unmasked: false, change: { before: { roles: ["OPS"] }, after: { roles: ["OPS", "SUP"] } } },
  ],
  next_cursor: "212",
};

const settingsV1 = {
  version: 1,
  settings: {
    name: "Sandbox Bank A",
    time_zone: "Asia/Hebron",
    currencies: ["ILS", "JOD", "USD"],
    work_start: "08:00",
    work_end: "16:00",
    business_days: ["SUN", "MON", "TUE", "WED", "THU"],
    holidays: [
      { date: "2026-12-25", name: "Christmas" },
      { date: "2027-01-01", name: "New Year" },
    ],
  },
  action_id: "act_a1",
  created_at: inMinutes(-40000),
};
const settingsV2 = { ...settingsV1, version: 2, settings: { ...settingsV1.settings, name: "Bank A" }, action_id: "act_a2", created_at: inMinutes(-9000) };

const adminRoles = {
  permissions: ["admin.users_roles", "customer.unmasked", "fraud_scores.view", "payment.inquiry", "transactions.view"],
  standard: [
    { name: "ADM", grants: { "admin.users_roles": "A" }, forbidden: ["customer.unmasked", "payment.inquiry"] },
    { name: "OPS", grants: { "transactions.view": "V", "payment.inquiry": "A" }, forbidden: ["admin.users_roles"] },
    { name: "SUP", grants: { "transactions.view": "V", "payment.inquiry": "P" }, forbidden: ["admin.users_roles"] },
    { name: "CSA", grants: { "transactions.view": "M" }, forbidden: ["fraud_scores.view", "payment.inquiry", "admin.users_roles"] },
    { name: "AUD", grants: { "transactions.view": "M", "admin.users_roles": "V" }, forbidden: ["payment.inquiry"] },
  ],
  custom: [{ name: "OPS-NIGHT", base: "OPS", grants: { "transactions.view": "V" }, created_at: at(-5 * 86_400_000), in_sign_on: false }],
  allowed_actions: ["change_custom_role"],
};

const notifications = {
  items: [
    { id: "ntf_a", code: "fraud_alert.new", severity: "CRITICAL", for: "FRA", object_id: "fa_01", link: "/fraud/alerts/fa_01", state: "OPEN", step: 0, created_at: inMinutes(-2) },
    {
      id: "ntf_b",
      code: "exception.escalated",
      severity: "HIGH",
      for: "OPS",
      object_id: "ex_03",
      link: "/exceptions/ex_03",
      state: "OPEN",
      step: 1,
      created_at: inMinutes(-6),
      ack_due_at: inMinutes(9),
    },
    { id: "ntf_c", code: "action.pending", severity: "NORMAL", for: "OPS", object_id: "act_42", link: "/exceptions/approvals", state: "OPEN", step: 0, created_at: inMinutes(-12) },
    {
      id: "ntf_d",
      code: "report.ready",
      severity: "NORMAL",
      for: "you",
      object_id: "rpr_0123456789abcdef01234567",
      link: "/reports/runs/rpr_0123456789abcdef01234567",
      state: "ACKNOWLEDGED",
      step: 0,
      created_at: inMinutes(-40),
      acknowledged_at: inMinutes(-30),
      acknowledged_by: "u_1042",
    },
  ],
  open: 3,
  next_cursor: null,
};

const notificationRoutes = {
  current: {
    version: 2,
    action_id: "act_r2",
    created_at: inMinutes(-1440),
    routes: [
      { recipient: "ENG_ON_CALL", min_severity: "CRITICAL", channels: ["SMS", "CHAT"], reference: "eng-rota", language: "en" },
      { recipient: "OPS", min_severity: "HIGH", channels: ["EMAIL"], reference: "ops-list", language: "ar" },
    ],
  },
  history: [],
  recipients: ["ADM", "VWR", "OPS", "SUP", "FRA", "FRM", "CMP", "CSA", "ENG", "AUD", "EXE", "HEAD_OF_RISK", "IBURAQ_OPERATIONS", "FINANCE", "CIO", "ENG_ON_CALL"],
  allowed_actions: ["change_notification_routes"],
};

export function routes(modules = ["overview", "live_monitor", "transactions", "face_recognition", "fraud_centre", "customers", "merchants", "exceptions", "reports", "integrations", "administration", "notifications"]) {
  return {
    "/api/me": { user_id: "u_1042", display_name: "Rana Haddad", roles: ["OPS"], modules, csrf_token: "csrf", expires_at: "2027-01-13T16:00:00Z" },
    "/api/stats": { period: "today", totals: { count: 203, approved: 196, declined: 7, value: "12871.50", currency: "ILS" }, series },
    "/api/payments": { items: payments, next_cursor: null, masked: false, may_export: true },
    "/api/payments/pay_01JHX4C2Q8": { ...payments[0], terminal_id: "term_001_01", funding_source_type: "account", station: "settled", masked: false,
      recall_until: "2099-01-01T00:00:00Z", allowed_actions: ["open_dispute"],
      recalls: [{ id: "rcl_01JHX5A1", payment_id: "pay_01JHX4C2Q8", status: "REJECTED", reason_code: "DUPL", answer_code: "CUST", requested_at: "2027-01-12T08:00:00Z" }],
      refunds: [{ id: "rfd_01JHX5B2", payment_id: "pay_01JHX4C2Q8", status: "COMPLETED", amount: "23.40", currency: "ILS" }] },
    "/api/payments/pay_01JHX4C2Q8/notes": { items: [
      { id: "note_1", author_id: "u_sup", author_name: "Rami N.", text: "Shop called: goods returned the same day.", created_at: at(-7_200_000), file: { name: "letter.pdf", size: 9, sha256: "ab" } },
      { id: "note_2", author_id: "u_1042", author_name: "Lina K.", text: "سيتصل العميل غدًا.", created_at: at(-300_000), editable_until: at(600_000) } ] },
    "/api/payments/pay_01JHX4C2Q8/journey": { items: journey, next_cursor: null },
    "/api/events": liveEvents,
    "/api/exceptions": { items: exceptions, next_cursor: null },
    "/api/integrations/status": { reported: true, items: integrations },
    "/api/integrations/sdk": {
      min_version: "1.4.0",
      rollout_percent: 0,
      cohorts: ["staff"],
      kill_switch: false,
      version: 3,
      changed_at: "2027-01-12T09:15:00Z",
      allowed_actions: ["change_sdk_settings"],
      fallback: "bank-confirmation",
      face_check: { min_match: "0.90", min_liveness: "0.90", min_rppg: "0.60", max_deepfake: "0.10" },
    },
    "/api/integrations/sdk/history": {
      items: [
        { version: 3, rollout_percent: 0, cohorts: ["staff"], kill_switch: false, changed_at: "2027-01-12T09:15:00Z", changed_by: "u_eng_2", approved_by: "u_frm_1" },
        { version: 2, rollout_percent: 1, cohorts: ["staff"], kill_switch: false, changed_at: "2027-01-05T09:15:00Z", changed_by: "u_eng_1", approved_by: "u_frm_1" },
        { version: 0, rollout_percent: 0, cohorts: [], kill_switch: false },
      ],
      next_cursor: null,
    },
    "/api/integrations/sdk/devices": {
      as_of: "2027-01-12T10:00:00Z",
      days: 30,
      devices: 120,
      by_settings_version: [
        { version: 3, devices: 70 },
        { version: 2, devices: 30 },
      ],
      not_reported: 20,
      by_sdk_version: [
        { sdk_version: "1.5.0", devices: 90 },
        { sdk_version: "1.3.2", devices: 30 },
      ],
    },
    "/api/reconciliation/runs": {
      items: [
        { id: "rcr_2", business_date: "2027-01-12", rail: "bank", status: "BREAKS", matched: 196, breaks: 1 },
        { id: "rcr_3", business_date: "2027-01-12", rail: "card", status: "MATCHED", matched: 21, breaks: 0 },
        { id: "rcr_1", business_date: "2027-01-11", rail: "bank", status: "MATCHED", matched: 188, breaks: 0 },
      ],
      next_cursor: null,
    },
    "/api/reconciliation/breaks": {
      items: [{ id: "rcb_1", run_id: "rcr_2", payment_id: "pay_01JHX4BQ0K", end_to_end_id: "FPL20270112A", kind: "missing_in_iburaq", exception_id: "ex_04" }],
      next_cursor: null,
    },
    "/api/actions": pendingActions,
    "/api/reports": { items: reportCatalogue },
    "/api/reports/schedules": {
      items: [
        { id: "rps_0123456789abcdef01234567", report_id: "RP-01", frequency: "daily", time: "07:30", period: "previous_day", format: "pdf", language: "en", recipients: ["SUP"], sftp: true, status: "ACTIVE", next_at: at(3_600_000), last_run_id: reportRun.id, last_outcome: "OK" },
        { id: "rps_1123456789abcdef01234567", report_id: "RP-04", frequency: "monthly", month_day: 1, time: "06:15", period: "previous_month", format: "xlsx", language: "ar", recipients: [], sftp: false, status: "STOPPED", stop_reason: "NOT_PERMITTED", next_at: at(0) },
      ],
    },
    "/api/reports/schedules/options": { recipients: ["AUD", "OPS", "SUP"], sftp: true, time_zone: "Asia/Hebron" },
    "/api/reports/custom": {
      items: [{ id: "rpc_0123456789abcdef01234567", name: "Value by currency", report_id: "RP-01", shape: { columns: [], filters: [], group_by: ["currency"], sums: ["credited_value"] } }],
    },
    "/api/reports/runs": { items: [reportRun] },
    [`/api/reports/runs/${reportRun.id}`]: reportRun,
    "/api/face-checks": { items: faceChecks, next_cursor: null, fraud_queue: true },
    "/api/face-checks/stats": faceStats,
    "/api/face-checks/fc_01JHX4BZ7T": { ...faceChecks[1], allowed_actions: ["label_face_check"] },
    "/api/fraud/alerts": { items: fraudAlerts, next_cursor: null, allowed_actions: ["update_fraud_alert", "create_fraud_case"] },
    "/api/integrations/settings/iburaq": {
      service: "iburaq", version: 2, changed_at: inMinutes(-9000), changed_by: "u_3001", approved_by: "u_3002", testable: true, allowed_actions: ["change_integration"],
      settings: { participant_id: "PS-0077", bank_bic: "SBKAPS22", slow_after_seconds: "20" },
      fields: [
        { name: "participant_id", type: "text", required: true, applied: false },
        { name: "bank_bic", type: "bic", required: true, applied: false },
        { name: "connector_reference", type: "reference", required: false, applied: false },
        { name: "answer_expected_seconds", type: "number", required: false, applied: true, default: "10", min: 5, max: 60 },
        { name: "slow_after_seconds", type: "number", required: false, applied: true, default: "10", min: 1, max: 60 },
        { name: "unknown_limit", type: "number", required: false, applied: true, default: "3", min: 1, max: 100 },
      ],
    },
    "/api/integrations/settings/iburaq/history": {
      items: [
        { version: 2, settings: { participant_id: "PS-0077", bank_bic: "SBKAPS22", slow_after_seconds: "20" }, changed_at: inMinutes(-9000), changed_by: "u_3001", approved_by: "u_3002" },
        { version: 1, settings: { participant_id: "PS-0077", bank_bic: "SBKAPS22" }, changed_at: inMinutes(-20000), changed_by: "u_3002", approved_by: "u_3001" },
      ],
      next_cursor: null,
    },
    "/api/integrations/settings/iburaq/connection": { service: "iburaq", checked: "connector", ok: true, latency_ms: 41, checked_at: inMinutes(0) },
    "/api/payments/pay_01JHX4C2Q8/messages": {
      items: [
        {
          type: "pacs.008", direction: "sent", timestamp: at(0),
          formatted: { Document: { FIToFICstmrCdtTrf: { GrpHdr: { MsgId: "BK20270112001", NbOfTxs: "1" }, CdtTrfTxInf: { IntrBkSttlmAmt: { "@Ccy": "ILS", value: "87.50" }, Cdtr: { Nm: "Coffee Corner" } } } } },
          raw_xml: "<Document><FIToFICstmrCdtTrf><GrpHdr><MsgId>BK20270112001</MsgId><NbOfTxs>1</NbOfTxs></GrpHdr></FIToFICstmrCdtTrf></Document>",
        },
        { type: "pacs.002", direction: "received", timestamp: at(2000), status_code: "ACSC", formatted: { Document: { FIToFIPmtStsRpt: { TxInfAndSts: { TxSts: "ACSC" } } } }, raw_xml: "<Document/>" },
      ],
      masked: false,
    },
    "/api/payments/pay_01JHX4C2Q8/evidence": {
      key_id: "key_01JHX4", device_id: "dev_01JHX4", signature_valid: false, differs: ["amount"], attestation: "passed", checked_at: at(5000), masked: false,
      liveness_evidence_sha256: "3a7bd3e2360a3d29eea436fcfb7e44c735d117c42d1c1835420b6b9942dd4f1b",
      challenge: { request_id: "prq_01", amount: "17.50", currency: "ILS", merchant_id: "mer_001", merchant_name: "Coffee Corner", terminal_id: "term_001_01", step_up: false, issued_at: at(-9000), signed_at: at(-3000) },
    },
    "/api/payments/pay_01JHX4BZ7T/risk": {
      score: 93,
      band: "CRITICAL",
      model_version: "risk-1.4.0",
      reasons: ["New device", "Night-time high value"],
      reason_details: [
        { code: "NEW_DEVICE", text: "New device", points: 22 },
        { code: "NIGHT_HIGH_VALUE", text: "Night-time high value", points: 18 },
      ],
      action: "DECLINE",
      rules_version: "rules-7",
      assessed_at: at(0),
    },
    "/api/payments/pay_01JHX4C2Q8/risk": { score: 12, band: "LOW", model_version: "risk-1.4.0", reasons: [], reason_details: [], action: "APPROVE" },
    "/api/fraud/holds": {
      items: [
        { payment_id: "pay_01JHX4D009", amount: "990.00", currency: "ILS", merchant_id: "mer_004", risk_band: "HIGH", held_at: inMinutes(-3), hold_until: inMinutes(12) },
        { payment_id: "pay_01JHX4D010", amount: "2400.00", currency: "ILS", merchant_id: "mer_002", risk_band: "HIGH", held_at: inMinutes(-14), hold_until: inMinutes(1) },
      ],
      next_cursor: null,
      allowed_actions: ["decide_hold"],
    },
    "/api/fraud/cases": { items: [{ ...fraudCase, entries: undefined, open_tasks: 1, updated_at: inMinutes(-80) }], next_cursor: null, allowed_actions: ["create_fraud_case"] },
    "/api/fraud/cases/fcs_01": fraudCase,
    "/api/fraud/watchlists": {
      entries: [
        { kind: "device", value: "dev_A1B2C3", reason: "stolen phone", added_at: inMinutes(-600), added_by: "u_1042" },
        { kind: "merchant", value: "mer_017", expires_at: inMinutes(-1), added_at: inMinutes(-9000) },
      ],
      masked: false,
      allowed_actions: ["update_watchlists"],
    },
    "/api/fraud/rules": {
      items: [
        { id: "limits.ILS.max_payment", description: "Largest single payment", enabled: true, value: "5000.00", unit: "amount", currency: "ILS", level: "bank", stricter: "lower", facepal_limit: "20000.00" },
        { id: "rules.velocity_points", description: "Points for five payments in ten minutes", enabled: true, value: "25", unit: "points", level: "bank", stricter: "higher", facepal_limit: "15" },
        { id: "bands.high_from", description: "High band starts at", enabled: true, value: "70", unit: "score", level: "model", stricter: "lower", facepal_limit: "80" },
      ],
      next_cursor: null,
      allowed_actions: ["propose_rule_change"],
    },
    [`/api/customers/${customer.fpid}`]: customer,
    [`/api/customers/${customer.fpid}/payments`]: { items: payments, next_cursor: null, masked: false },
    [`/api/customers/${customer.fpid}/face-checks`]: { items: faceChecks, next_cursor: null },
    "/api/merchants": merchants,
    "/api/merchants/mer_001": merchant,
    "/api/merchants/mer_001/payments": { items: merchantPayments, next_cursor: null },
    "/api/admin/users": adminUsers,
    "/api/admin/roles": adminRoles,
    "/api/admin/settings": { current: settingsV2, history: [settingsV2, settingsV1], allowed_actions: ["change_bank_settings"] },
    "/api/audit": auditEntries,
    "/api/integrations/maintenance": maintenanceWindows,
    "/api/notifications/summary": { open: 3, critical: 1, latest: "40" },
    "/api/notifications": notifications,
    "/api/admin/notification-routes": notificationRoutes,
    "/api/fraud/stats": {
      from: at(-86_400_000),
      to: at(0),
      total: 12,
      open: 4,
      closed_fraud: 3,
      closed_genuine: 5,
      median_minutes_to_close: 42,
      breached: 1,
      by_type: { RISK_HIGH: 7, WATCHLIST_HIT: 5 },
      by_priority: { P1: 2, P2: 10 },
      value_saved: [{ currency: "ILS", amount: "15400.00" }],
    },
  };
}

/**
 * Serves dist/ with the SPA fallback and answers /api from [answers], with the BFF's own
 * security headers (services/dashboard-bff/src/main/resources/security-headers.json, NF-12), so
 * a page that breaks the Content Security Policy fails here.
 */
export async function serve(answers) {
  const { createServer } = await import("node:http");
  const { readFile } = await import("node:fs/promises");
  const security = JSON.parse(
    await readFile(new URL("../../../../services/dashboard-bff/src/main/resources/security-headers.json", import.meta.url), "utf8"),
  );
  const { extname, join, normalize } = await import("node:path");
  const root = new URL("../../dist/", import.meta.url).pathname;
  const types = { ".html": "text/html", ".js": "text/javascript", ".css": "text/css", ".woff2": "font/woff2", ".woff": "font/woff" };
  const server = createServer(async (req, res) => {
    for (const [k, v] of Object.entries(security)) res.setHeader(k, v);
    const url = new URL(req.url, "http://x");
    if (url.pathname === "/api/events" && Array.isArray(answers["/api/events"])) {
      // Held open like the real stream; the events arrive at once, then only keep-alives.
      res.writeHead(200, { "Content-Type": "text/event-stream", "Cache-Control": "no-store" });
      res.write("retry: 1000\n\n");
      for (const e of answers["/api/events"]) res.write(`id: ${e.id}\ndata: ${JSON.stringify(e)}\n\n`);
      return;
    }
    if (url.pathname.startsWith("/api/")) {
      const body = answers[url.pathname];
      res.writeHead(body ? 200 : 404, { "Content-Type": "application/json" });
      return res.end(JSON.stringify(body ?? { code: "NOT_FOUND" }));
    }
    const file = normalize(join(root, url.pathname));
    let data;
    let type = types[extname(file)] ?? "application/octet-stream";
    try {
      if (!file.startsWith(root) || !extname(file)) throw new Error("spa");
      data = await readFile(file);
    } catch {
      data = await readFile(join(root, "index.html"));
      type = "text/html";
    }
    res.writeHead(200, { "Content-Type": type });
    res.end(data);
  });
  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  return { url: `http://127.0.0.1:${server.address().port}`, close: () => {
      server.closeAllConnections();
      server.close();
    } };
}
