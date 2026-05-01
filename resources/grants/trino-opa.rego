# OPA (Open Policy Agent) policy for Trino restricting the LakeView
# observer to Iceberg metadata pseudo-tables.
#
# Pair with Trino's `opa` access-control plugin
# (https://trino.io/docs/current/security/opa-access-control.html).
#
# This policy:
#   - allows SELECT on tables whose name ends in a `$<metadata_view>`
#     suffix (e.g. orders$files, events$snapshots),
#   - denies SELECT on every other table,
#   - allows the basic catalog/schema visibility actions LakeView needs
#     to discover what to scan.
#
# The principal field assumes the LakeView service authenticates as
# `lakeview_svc`. Adjust to match your auth wiring (group / role / OIDC
# claim) by replacing the `is_lakeview` rule.

package trino

default allow := false

# ---- Identity check ----------------------------------------------------

is_lakeview {
    input.context.identity.user == "lakeview_svc"
}

is_lakeview {
    input.context.identity.groups[_] == "lakeview"
}

# ---- Metadata-only SELECT ---------------------------------------------

metadata_suffixes := {
    "$files", "$snapshots", "$manifests", "$partitions",
    "$history", "$refs", "$metadata_log_entries",
    "$all_data_files", "$all_manifests", "$properties"
}

is_metadata_table(name) {
    suffix := metadata_suffixes[_]
    endswith(name, suffix)
}

allow {
    is_lakeview
    input.action.operation == "SelectFromColumns"
    input.action.resource.table.catalogName == "iceberg"
    is_metadata_table(input.action.resource.table.tableName)
}

# ---- Discovery actions LakeView needs ----------------------------------

discovery_ops := {
    "ShowCatalogs", "ShowSchemas", "ShowTables",
    "ShowColumns", "FilterCatalogs", "FilterSchemas",
    "FilterTables", "FilterColumns",
    "AccessCatalog", "ShowCreateTable"
}

allow {
    is_lakeview
    discovery_ops[input.action.operation]
}
