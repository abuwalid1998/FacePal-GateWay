# opa test services/dashboard-bff/policy: the BRD's permission matrix, maker-checker rules and
# access rules, one test per requirement ID where the BRD has one. The matrix below is typed
# again from the BRD, independently of data.json, so a slip in either one fails.
package facepal.dashboard_test

import rego.v1

import data.facepal.dashboard

roles := ["ADM", "VWR", "OPS", "SUP", "FRA", "FRM", "CMP", "CSA", "ENG", "AUD", "EXE"]

# Permission: one cell per role in the order above; "-" is no access.
brd_matrix := {
	"overview.view": ["V", "V", "V", "V", "V", "V", "V", "V", "V", "V", "V"],
	"transactions.view": ["-", "M", "V", "V", "V", "V", "V", "M", "-", "M", "-"],
	"customer.unmasked": ["-", "-", "V", "V", "V", "V", "V", "V", "-", "-", "-"],
	"journey.view": ["-", "V", "V", "V", "V", "V", "V", "-", "V", "V", "-"],
	"face_checks.view": ["-", "-", "V", "V", "V", "V", "V", "-", "-", "V", "-"],
	"fraud_scores.view": ["-", "-", "-", "-", "V", "V", "V", "-", "-", "V", "-"],
	"face_fraud_queue.view": ["-", "-", "-", "-", "V", "V", "V", "-", "-", "V", "-"],
	"fraud_alerts.work": ["-", "-", "-", "-", "A", "A", "A", "-", "-", "-", "-"],
	"fraud.confirm_close": ["-", "-", "-", "-", "A", "P", "P", "-", "-", "-", "-"],
	"customer.block": ["-", "-", "-", "-", "A", "A", "A", "A", "-", "-", "-"],
	"customer.unblock": ["-", "-", "-", "-", "A", "P", "-", "-", "-", "-", "-"],
	"payment.inquiry": ["-", "-", "A", "A", "A", "A", "-", "-", "-", "-", "-"],
	"payment.repair": ["-", "-", "A", "P", "-", "-", "-", "-", "-", "-", "-"],
	"payment.recall_refund": ["-", "-", "A", "P", "A", "P", "-", "-", "-", "-", "-"],
	"merchant.suspend": ["-", "-", "-", "-", "A", "P", "A", "-", "-", "-", "-"],
	"reports.run": ["-", "V", "A", "A", "A", "A", "A", "-", "A", "A", "A"],
	"reports.regulatory": ["-", "-", "-", "-", "-", "V", "A", "-", "-", "V", "-"],
	"data.export": ["-", "-", "A", "A", "A", "A", "A", "-", "-", "A", "A"],
	"integrations.pma": ["-", "-", "-", "-", "-", "-", "-", "-", "A", "V", "-"],
	"integrations.sdk": ["-", "-", "-", "-", "-", "P", "-", "-", "A", "V", "-"],
	"integrations.gateway": ["-", "-", "-", "-", "-", "-", "-", "-", "A", "V", "-"],
	"integrations.status": ["V", "V", "V", "V", "V", "V", "V", "V", "V", "V", "V"],
	"admin.users_roles": ["A", "-", "-", "-", "-", "-", "-", "-", "-", "V", "-"],
	"admin.audit_log": ["V", "-", "-", "-", "-", "-", "V", "-", "-", "V", "-"],
}

user(id, rs) := {"id": id, "roles": rs, "elevated": false}

view(rs, perm) := r if {
	r := dashboard.decision with input as {"user": user("u_1", rs), "request": {"kind": "view", "permission": perm}}
}

act(id, rs, action) := r if {
	r := dashboard.decision with input as {"user": user(id, rs), "request": {"kind": "act", "action": action}}
}

approve(id, rs, action, maker) := r if {
	r := dashboard.decision with input as {
		"user": user(id, rs),
		"request": {"kind": "approve", "action": action, "maker": maker},
	}
}

# Every cell of the matrix: each role holds exactly the BRD's level, and nothing else.
test_permission_matrix_matches_the_brd if {
	mismatches := [sprintf("%s %s: brd %s, policy %v", [perm, role, want, got]) |
		some perm, cells in brd_matrix
		some i, role in roles
		want := cells[i]
		got := dashboard.levels(perm) with input as {"user": user("u", [role])}
		not same(want, got)
	]
	count(mismatches) == 0
}

same("-", got) if count(got) == 0

same(want, got) if {
	want != "-"
	got == {want}
}

test_matrix_has_no_permission_the_brd_lacks if {
	{p | some p, _ in data.facepal.dashboard_tables.matrix} == {p | some p, _ in brd_matrix}
}

test_a_role_without_access_is_refused if {
	not view(["ENG"], "transactions.view").allow
	view(["ENG"], "transactions.view").reason == "NOT_PERMITTED"
}

# Access rule 4 and NF-14: masked views for M; unmasked only with customer.unmasked.
test_masked_roles_see_masked_data if {
	view(["CSA"], "transactions.view").masked
	view(["VWR"], "transactions.view").masked
	view(["AUD"], "transactions.view").masked
	not view(["OPS"], "transactions.view").masked
}

# Access rule 3: fraud scores are hidden from support agents.
test_support_agents_never_see_fraud_scores if {
	not view(["CSA"], "transactions.view").fraud_scores
	view(["FRA"], "transactions.view").fraud_scores
}

# BR-09 and "Maker-checker test": nobody approves their own action.
test_br_09_maker_cannot_approve_own_action if {
	act("u_1042", ["OPS"], "request_recall").allow
	act("u_1042", ["OPS"], "request_recall").needs_checker
	approve("u_1042", ["SUP", "OPS"], "request_recall", "u_1042").reason == "MAKER_CANNOT_APPROVE"
	approve("u_2077", ["SUP"], "request_recall", "u_1042").allow
}

# The signed headers name one role: the one that grants the act or the approval.
test_decisions_name_the_granting_role if {
	act("u", ["CSA", "OPS"], "request_recall").role == "OPS"
	approve("c", ["AUD", "SUP"], "request_recall", "m").role == "SUP"
	r := dashboard.decision with input as {
		"user": user("n", ["OPS-NIGHT"]),
		"custom_roles": {"OPS-NIGHT": {"base": "OPS", "grants": {"payment.inquiry": "A"}}},
		"request": {"kind": "act", "action": "send_inquiry"},
	}
	r.role == "OPS-NIGHT"
}

# Every money-moving action needs a second person (stage U "Done when").
test_every_money_moving_action_needs_a_checker if {
	moving := [name | some name, rule in data.facepal.dashboard_tables.actions; rule.moves_money]
	count(moving) == 6
	every name in moving {
		count(data.facepal.dashboard_tables.actions[name].checkers) > 0
		act("m", data.facepal.dashboard_tables.actions[name].makers, name).needs_checker
	}
}

# Approval rules table: makers and checkers per action.
test_approval_rules_table if {
	act("u", ["OPS"], "send_inquiry").allow
	not act("u", ["OPS"], "send_inquiry").needs_checker
	act("u", ["SUP"], "resend_merchant_webhook").allow
	not act("u", ["FRA"], "resend_merchant_webhook").allow
	act("u", ["OPS"], "retry_technical_reject").expires_minutes == 30
	not act("u", ["SUP"], "retry_technical_reject").allow
	approve("c", ["SUP"], "retry_technical_reject", "m").allow
	not approve("c", ["FRM"], "retry_technical_reject", "m").allow
	act("u", ["FRA"], "request_refund").expires_minutes == 1440
	approve("c", ["FRM"], "request_refund", "m").allow
	not approve("c", ["OPS"], "request_refund", "m").allow
	not act("u", ["CSA"], "request_recall").allow
	not act("u", ["AUD"], "request_recall").allow
	not act("u", ["EXE"], "send_inquiry").allow
}

# "Close exception as Written off": the checker is a supervisor with the elevated flag.
test_write_off_needs_an_elevated_checker if {
	not approve("c", ["SUP"], "write_off_exception", "m").allow
	dashboard.decision.allow with input as {
		"user": {"id": "c", "roles": ["SUP"], "elevated": true},
		"request": {"kind": "approve", "action": "write_off_exception", "maker": "m"},
	}
}

# FC-06 (ADR-0040): the fraud roles label a face check themselves; nobody else may.
test_fc_06_fraud_roles_label_face_checks_without_a_checker if {
	act("a", ["FRA"], "label_face_check").allow
	not act("a", ["FRA"], "label_face_check").needs_checker
	act("b", ["CMP"], "label_face_check").allow
	not act("c", ["OPS"], "label_face_check").allow
	not act("d", ["AUD"], "label_face_check").allow
}

# CU-03, CU-04, CU-06 (ADR-0043): blocks and re-enrolment without a checker; lifting a block
# and changing limits weaken a control, so FRA makes and FRM checks.
test_cu_customer_controls if {
	every action in ["block_customer", "force_re_enrolment"] {
		every role in ["FRA", "FRM", "CMP", "CSA"] {
			act("a", [role], action).allow
			not act("a", [role], action).needs_checker
		}
		not act("b", ["OPS"], action).allow
		not act("b", ["AUD"], action).allow
	}
	every action in ["unblock_customer", "change_customer_limits"] {
		act("a", ["FRA"], action).needs_checker
		act("a", ["FRA"], action).expires_minutes == 1440
		approve("c", ["FRM"], action, "a").allow
		not approve("c", ["CMP"], action, "a").allow
		not act("b", ["CSA"], action).allow
		not act("b", ["OPS"], action).allow
	}
}

# ME-03 (ADR-0044): suspending and reinstating a merchant are made by FRA or CMP and checked by FRM.
test_me_03_suspend_and_reinstate_merchant_need_frm if {
	every action in ["suspend_merchant", "reinstate_merchant"] {
		act("a", ["FRA"], action).needs_checker
		act("a", ["CMP"], action).needs_checker
		act("a", ["FRA"], action).expires_minutes == 1440
		approve("c", ["FRM"], action, "a").allow
		not approve("c", ["CMP"], action, "a").allow
		not approve("a", ["FRM"], action, "a").allow
		not act("b", ["FRM"], action).allow
		not act("b", ["OPS"], action).allow
		not act("b", ["AUD"], action).allow
	}
}

# AD-02, AD-03, AD-07 (ADR-0045), NT-02 routes (ADR-0046): an administrator proposes, a second administrator approves.
test_ad_administration_actions_need_a_second_administrator if {
	every action in ["disable_user", "enable_user", "change_custom_role", "change_bank_settings", "change_notification_routes"] {
		act("a", ["ADM"], action).needs_checker
		approve("b", ["ADM"], action, "a").allow
		not approve("a", ["ADM"], action, "a").allow
		not act("b", ["AUD"], action).allow
		not act("b", ["ENG"], action).allow
	}
}

# AD-02: nobody disables or enables themselves, as maker or as checker.
test_ad_02_nobody_disables_themselves if {
	every action in ["disable_user", "enable_user"] {
		r := dashboard.decision with input as {"user": user("a", ["ADM"]), "request": {"kind": "act", "action": action, "target_user": "a"}}
		r.reason == "OWN_ROLES"
		r2 := dashboard.decision with input as {
			"user": user("b", ["ADM"]),
			"request": {"kind": "approve", "action": action, "maker": "a", "target_user": "b"},
		}
		r2.reason == "OWN_ROLES"
		ok := dashboard.decision with input as {"user": user("a", ["ADM"]), "request": {"kind": "act", "action": action, "target_user": "c"}}
		ok.allow
	}
}

# IN-08 (ADR-0045): an engineer schedules a window and a second engineer approves; ending one
# early hides nothing and needs no checker.
test_in_08_maintenance_windows if {
	act("a", ["ENG"], "schedule_maintenance").needs_checker
	approve("b", ["ENG"], "schedule_maintenance", "a").allow
	not approve("a", ["ENG"], "schedule_maintenance", "a").allow
	not act("a", ["ADM"], "schedule_maintenance").allow
	not act("a", ["OPS"], "schedule_maintenance").allow
	c := act("a", ["ENG"], "cancel_maintenance")
	c.allow
	not c.needs_checker
}

# NT-01 (ADR-0046): the Notification centre is open to every role.
test_nt_01_every_role_opens_the_notification_centre if {
	every role in ["ADM", "VWR", "OPS", "SUP", "FRA", "FRM", "CMP", "CSA", "ENG", "AUD", "EXE"] {
		r := dashboard.decision with input as {"user": user("a", [role]), "request": {"kind": "view", "permission": "overview.view"}}
		r.allow
	}
}

# FD-06: closing a case as fraud needs FRM or CMP approval.
test_fd_06_closing_as_fraud_needs_frm_or_cmp if {
	act("a", ["FRA"], "close_case_as_fraud").needs_checker
	approve("b", ["CMP"], "close_case_as_fraud", "a").allow
	not approve("b", ["FRA"], "close_case_as_fraud", "a").allow
}

# FD-01, FD-04, FD-05, FD-07, FD-10 (ADR-0041): the fraud roles work alerts, cases and
# watchlists themselves, without a checker; nobody else may.
test_fd_fraud_roles_work_alerts_cases_and_watchlists_without_a_checker if {
	every action in ["update_fraud_alert", "create_fraud_case", "update_fraud_case", "add_case_entry", "refer_case_to_compliance", "update_watchlists"] {
		act("a", ["FRA"], action).allow
		not act("a", ["FRA"], action).needs_checker
		act("b", ["FRM"], action).allow
		act("c", ["CMP"], action).allow
		not act("d", ["OPS"], action).allow
		not act("e", ["AUD"], action).allow
		not act("f", ["CSA"], action).allow
	}
}

# FD-06: only a fraud manager reopens a closed case.
test_fd_06_only_a_fraud_manager_reopens if {
	act("a", ["FRM"], "reopen_case").allow
	not act("a", ["FRM"], "reopen_case").needs_checker
	not act("b", ["FRA"], "reopen_case").allow
	not act("c", ["CMP"], "reopen_case").allow
}

# FD-08: a rule change takes effect only once a fraud manager approves it.
test_fd_08_rule_changes_need_the_fraud_manager if {
	act("a", ["FRA"], "propose_rule_change").needs_checker
	act("b", ["FRM"], "propose_rule_change").allow
	approve("c", ["FRM"], "propose_rule_change", "a").allow
	not approve("c", ["FRA"], "propose_rule_change", "a").allow
	not approve("c", ["CMP"], "propose_rule_change", "a").allow
	not act("d", ["CMP"], "propose_rule_change").allow
}

# Access rule 5: SDK changes need fraud manager approval.
test_sdk_changes_need_the_fraud_manager if {
	act("e", ["ENG"], "change_sdk_settings").needs_checker
	approve("f", ["FRM"], "change_sdk_settings", "e").allow
	not approve("g", ["ENG"], "change_sdk_settings", "e").allow
}

# Access rule 2 and AD-02: role changes need a second administrator; never your own roles.
test_ad_02_role_changes_need_a_second_admin_and_never_your_own if {
	act("a1", ["ADM"], "change_user_roles").needs_checker
	approve("a2", ["ADM"], "change_user_roles", "a1").allow
	r := dashboard.decision with input as {
		"user": user("a1", ["ADM"]),
		"request": {"kind": "act", "action": "change_user_roles", "target_user": "a1"},
	}
	r.reason == "OWN_ROLES"
	r2 := dashboard.decision with input as {
		"user": user("a2", ["ADM"]),
		"request": {"kind": "approve", "action": "change_user_roles", "maker": "a1", "target_user": "a2"},
	}
	r2.reason == "OWN_ROLES"
}

define(role) := r if {
	r := dashboard.decision with input as {"user": user("a", ["ADM"]), "request": {"kind": "define_role", "role": role}}
}

# AD-03: granting a fraud-score permission to a CSA clone is refused.
test_ad_03_granting_fraud_scores_to_csa_is_refused if {
	r := define({"name": "CSA-SENIOR", "base": "CSA", "grants": {"transactions.view": "M", "fraud_scores.view": "V"}})
	not r.allow
	r.problems == ["FORBIDDEN:fraud_scores.view"]
	define({"name": "CSA-SENIOR", "base": "CSA", "grants": {"transactions.view": "M", "customer.block": "A"}}).allow
	"NAME_TAKEN" in define({"name": "OPS", "base": "OPS", "grants": {}}).problems
	"FORBIDDEN:payment.inquiry" in define({"name": "AUD-X", "base": "AUD", "grants": {"payment.inquiry": "A"}}).problems
}

# AD-03 (ADR-0045): the roles page reads the matrix and each family's barred permissions;
# only those who see users and roles may.
test_ad_03_the_matrix_for_the_roles_page if {
	r := dashboard.decision with input as {"user": user("a", ["AUD"]), "request": {"kind": "matrix"}}
	r.allow
	r.matrix["transactions.view"].CSA == "M"
	"fraud_scores.view" in r.forbidden.CSA
	"payment.inquiry" in r.forbidden.AUD
	r.forbidden.AUD != []
	not "payment.inquiry" in r.forbidden.OPS
	not dashboard.decision.allow with input as {"user": user("f", ["FRA"]), "request": {"kind": "matrix"}}
}

# A cloned role acts within its grants and can never use a forbidden one, even if stored.
test_custom_roles_act_within_their_grants if {
	custom := {"OPS-NIGHT": {"base": "OPS", "grants": {"payment.inquiry": "A", "fraud_scores.view": "V"}}}
	dashboard.decision.allow with input as {
		"user": user("n", ["OPS-NIGHT"]), "custom_roles": custom,
		"request": {"kind": "act", "action": "send_inquiry"},
	}
	not dashboard.decision.allow with input as {
		"user": user("n", ["OPS-NIGHT"]), "custom_roles": custom,
		"request": {"kind": "act", "action": "request_recall"},
	}
	not dashboard.decision.allow with input as {
		"user": user("n", ["OPS-NIGHT"]), "custom_roles": custom,
		"request": {"kind": "view", "permission": "fraud_scores.view"},
	}
}

# Dashboard map: each user sees only the modules their role allows.
test_each_role_sees_only_its_modules if {
	m := func_modules(["CSA"])
	"transactions" in m
	not "fraud_centre" in m
	not "administration" in m
	e := func_modules(["ENG"])
	"integrations" in e
	not "transactions" in e
	a := func_modules(["ADM"])
	"administration" in a
	not "exceptions" in a
}

func_modules(rs) := r if {
	r := dashboard.decision.modules with input as {"user": user("u", rs), "request": {"kind": "menu"}}
}

test_an_unknown_request_is_refused if {
	not dashboard.decision.allow with input as {"user": user("u", ["ADM"]), "request": {"kind": "delete_everything"}}
	not dashboard.decision.allow with input as {"user": user("u", ["OPS"]), "request": {"kind": "act", "action": "unknown"}}
}

# ADR-0063: a dispute is opened by one person who can inquire on a payment; it moves no money.
test_open_dispute if {
	act("u", ["OPS"], "open_dispute").allow
	act("u", ["FRA"], "open_dispute").allow
	act("u", ["FRM"], "open_dispute").allow
	act("u", ["SUP"], "open_dispute").allow
	not act("u", ["OPS"], "open_dispute").needs_checker
	not act("u", ["CSA"], "open_dispute").allow
	not act("u", ["AUD"], "open_dispute").allow
	not act("u", ["EXE"], "open_dispute").allow
	not act("u", ["CMP"], "open_dispute").allow
}

# BR-11 (ADR-0080): a large export needs a supervisor or a fraud manager, never the one who asked.
test_br_11_a_large_export_needs_a_supervisor_or_a_fraud_manager if {
	every role in ["OPS", "SUP", "FRA", "FRM", "CMP", "AUD", "EXE"] {
		act("a", [role], "export_data").needs_checker
	}
	approve("b", ["SUP"], "export_data", "a").allow
	approve("b", ["FRM"], "export_data", "a").allow
	not approve("a", ["SUP"], "export_data", "a").allow
	not approve("b", ["OPS"], "export_data", "a").allow
	not act("a", ["ENG"], "export_data").allow
	not act("a", ["CSA"], "export_data").allow
}
