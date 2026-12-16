# The bank dashboard's roles, permissions and maker-checker rules (ADR-0026). The BFF asks
# POST /v1/data/facepal/dashboard/decision before every read and action and fails closed.
# The tables are data.json (from the BRD), at data.facepal.dashboard_tables; this file only reads them.
#
# input.user:      {"id": "u_1042", "roles": ["OPS"], "elevated": false}
# input.custom_roles (optional): {"OPS-NIGHT": {"base": "OPS", "grants": {"payment.inquiry": "A"}}}
# input.request, by kind:
#   view     {"permission": "transactions.view"}
#   act      {"action": "request_recall", "target_user": "u_7"?}
#   approve  {"action": "request_recall", "maker": "u_1042", "target_user": "u_7"?}
#   menu     {}
#   define_role {"role": {"name": "...", "base": "OPS", "grants": {...}}}
#   matrix   {}  (AD-03: the matrix and what each family may never hold, for the roles page)
package facepal.dashboard

import rego.v1

d := data.facepal.dashboard_tables

default decision := {"allow": false, "reason": "NOT_PERMITTED"}

# --- what a role holds -------------------------------------------------------------------

standard(role) if role in d.roles

base_of(role) := role if standard(role)

base_of(role) := input.custom_roles[role].base if not standard(role)

action_permissions := {r.permission | some r in d.actions}

# A permission a custom role may never hold: forbidden for its family, or an action
# permission in a read-only family (VWR, AUD, EXE).
barred(base, perm) if perm in d.forbidden[base]

barred(base, perm) if {
	base in d.read_only_families
	perm in action_permissions
}

level(role, perm) := d.matrix[perm][role] if standard(role)

level(role, perm) := lvl if {
	not standard(role)
	c := input.custom_roles[role]
	c.base in d.roles
	lvl := c.grants[perm]
	not barred(c.base, perm)
}

levels(perm) := {lvl | some role in input.user.roles; lvl := level(role, perm)}

full_view(perm) if {
	some lvl in levels(perm)
	lvl != "M"
}

any_view(perm) if count(levels(perm)) > 0

default sees(_) := false

sees(perm) if full_view(perm)

# --- view ----------------------------------------------------------------------------------

decision := {
	"allow": true,
	"masked": masked(input.request.permission),
	"fraud_scores": sees("fraud_scores.view"),
} if {
	input.request.kind == "view"
	any_view(input.request.permission)
}

# Rule 4: masked unless the role sees the permission in full and may see unmasked customer data.
masked(perm) := false if {
	full_view(perm)
	full_view("customer.unmasked")
}

masked(perm) if not unmasked_ok(perm)

unmasked_ok(perm) if {
	full_view(perm)
	full_view("customer.unmasked")
}

# --- act (maker) ---------------------------------------------------------------------------

may_make_as(role, rule) if {
	base_of(role) in rule.makers
	level(role, rule.permission) in {"A", "P"}
}

# Standard roles named in the maker list act even where the matrix spells the permission
# differently (for example resending a webhook under payment.inquiry).
may_make_as(role, rule) if {
	standard(role)
	role in rule.makers
}

# The user's roles that may make the action; the first one, in sorted order, is the role the
# signed X-FacePal-Actor header names.
making_roles(rule) := sort([role | some role in input.user.roles; may_make_as(role, rule)])

# Actions on a user's own account: nobody changes their own roles or disables or enables
# themselves, as maker or as checker (AD-02, ADR-0045).
user_actions := {"change_user_roles", "disable_user", "enable_user"}

own_roles if {
	input.request.action in user_actions
	input.request.target_user == input.user.id
}

decision := {
	"allow": true,
	"needs_checker": count(rule.checkers) > 0,
	"checkers": rule.checkers,
	"expires_minutes": rule.expires_minutes,
	"moves_money": rule.moves_money,
	"role": making_roles(rule)[0],
} if {
	input.request.kind == "act"
	rule := d.actions[input.request.action]
	count(making_roles(rule)) > 0
	not own_roles
}

decision := {"allow": false, "reason": "OWN_ROLES"} if {
	input.request.kind == "act"
	own_roles
}

decision := {"allow": false, "reason": "OWN_ROLES"} if {
	input.request.kind == "approve"
	input.request.maker != input.user.id
	own_roles
}

# --- approve (checker) ---------------------------------------------------------------------

may_check_as(role, rule) if {
	standard(role)
	role in rule.checkers
}

may_check_as(role, rule) if {
	not standard(role)
	base_of(role) in rule.checkers
	level(role, rule.permission) in {"A", "P"}
}

checking_roles(rule) := sort([role | some role in input.user.roles; may_check_as(role, rule)])

elevated_ok(rule) if not rule.checker_elevated

elevated_ok(_) if input.user.elevated == true

decision := {"allow": true, "role": checking_roles(rule)[0]} if {
	input.request.kind == "approve"
	rule := d.actions[input.request.action]
	count(rule.checkers) > 0
	input.request.maker != input.user.id
	count(checking_roles(rule)) > 0
	elevated_ok(rule)
	not own_roles
}

# BR-09: never your own action, whatever your role.
decision := {"allow": false, "reason": "MAKER_CANNOT_APPROVE"} if {
	input.request.kind == "approve"
	input.request.maker == input.user.id
}

# --- menu ----------------------------------------------------------------------------------

modules := {
	"overview": ["overview.view"],
	"live_monitor": ["journey.view"],
	"transactions": ["transactions.view"],
	"face_recognition": ["face_checks.view"],
	"fraud_centre": ["fraud_scores.view", "fraud_alerts.work"],
	"customers": ["transactions.view"],
	"merchants": ["transactions.view"],
	"exceptions": ["payment.inquiry", "payment.repair", "payment.recall_refund"],
	"reports": ["reports.run", "reports.regulatory"],
	"integrations": ["integrations.status"],
	"administration": ["admin.users_roles", "admin.audit_log"],
	"notifications": ["overview.view"],
}

decision := {"allow": true, "modules": sort([m | some m, perms in modules; some p in perms; any_view(p)])} if {
	input.request.kind == "menu"
}

# --- define a custom role (AD-03) ------------------------------------------------------------

role_problems contains "UNKNOWN_BASE_ROLE" if {
	input.request.kind == "define_role"
	not input.request.role.base in d.roles
}

role_problems contains "NAME_TAKEN" if {
	input.request.kind == "define_role"
	input.request.role.name in d.roles
}

role_problems contains sprintf("FORBIDDEN:%s", [perm]) if {
	input.request.kind == "define_role"
	some perm, _ in input.request.role.grants
	barred(input.request.role.base, perm)
}

role_problems contains sprintf("UNKNOWN_LEVEL:%s", [perm]) if {
	input.request.kind == "define_role"
	some perm, lvl in input.request.role.grants
	not lvl in {"V", "M", "A", "P"}
}

role_problems contains sprintf("UNKNOWN_PERMISSION:%s", [perm]) if {
	input.request.kind == "define_role"
	some perm, _ in input.request.role.grants
	not d.matrix[perm]
}

decision := {"allow": true} if {
	input.request.kind == "define_role"
	count(role_problems) == 0
}

decision := {"allow": false, "reason": "CUSTOM_ROLE_REFUSED", "problems": sort([p | some p in role_problems])} if {
	input.request.kind == "define_role"
	count(role_problems) > 0
}

# --- the matrix, for the roles page (AD-03, ADR-0045) --------------------------------------

barred_list(base) := sort([perm | some perm, _ in d.matrix; barred(base, perm)])

decision := {
	"allow": true,
	"matrix": d.matrix,
	"roles": d.roles,
	"forbidden": {base: barred_list(base) | some base in d.roles},
} if {
	input.request.kind == "matrix"
	any_view("admin.users_roles")
}
