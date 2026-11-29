# Inputs of the Phase 7 storage test stack.
#
# Tiers (each separately approvable by the human; every enable flag defaults to OFF):
#   Tier 1  ordinary S3 bucket                      always created by this stack
#   Tier 2  + six DynamoDB tables                   enable_dynamodb   = true
#   Tier 3  + S3 Vectors bucket and five indexes    enable_s3_vectors = true
#   Tier 4  + Neptune (the only hourly-billed store) enable_neptune   = true
# With only the required variables set, a plan is Tier 1.

variable "expected_account_id" {
  description = "The only AWS account this configuration may touch (provider allowed_account_ids). Required; no default."
  type        = string
  nullable    = false

  validation {
    condition     = can(regex("^[0-9]{12}$", var.expected_account_id))
    error_message = "expected_account_id must be exactly 12 digits."
  }
}

variable "region" {
  description = "AWS region (us-east-2 only, as in the accepted Phase 6 root)."
  type        = string
  default     = "us-east-2"

  validation {
    condition     = var.region == "us-east-2"
    error_message = "Only us-east-2 is approved."
  }
}

# Planning environment name. This is NOT an approved deployment environment: open item O2 is NOT
# closed by this value. It only names the human-gated Phase 7 storage test stack.
variable "environment" {
  description = "Planning environment name (p7-storage-test only; O2 remains open)."
  type        = string

  validation {
    condition     = var.environment == "p7-storage-test"
    error_message = "Only the planning environment p7-storage-test is accepted. O2 is not closed."
  }
}

# ---------------------------------------------------------------- tiers

variable "enable_dynamodb" {
  description = "Tier 2: create the six DynamoDB tables."
  type        = bool
  default     = false
  nullable    = false
}

variable "enable_s3_vectors" {
  description = "Tier 3: create the S3 Vectors bucket and the five indexes."
  type        = bool
  default     = false
  nullable    = false
}

variable "enable_neptune" {
  description = "Tier 4: create the Neptune cluster, one instance and its isolated VPC. Hourly cost while it exists; needs explicit human approval (expensive-scale rule)."
  type        = bool
  default     = false
  nullable    = false
}

# ---------------------------------------------------------------- teardown switch

variable "allow_destroy" {
  description = <<-EOT
    false (default): DynamoDB and Neptune deletion protection ON, S3 and S3 Vectors force_destroy
    OFF, so `terraform destroy` fails instead of deleting data. Teardown is two human steps:
    apply once with allow_destroy = true, then destroy with allow_destroy = true (README.md).
  EOT
  type        = bool
  default     = false
  nullable    = false
}

# ---------------------------------------------------------------- S3 (tier 1)

variable "noncurrent_version_expiration_days" {
  description = "Days after which NONCURRENT object versions of the versioned data bucket expire. Current versions never expire by lifecycle."
  type        = number
  default     = 7

  validation {
    condition     = var.noncurrent_version_expiration_days >= 1 && var.noncurrent_version_expiration_days <= 365 && floor(var.noncurrent_version_expiration_days) == var.noncurrent_version_expiration_days
    error_message = "noncurrent_version_expiration_days must be a whole number from 1 to 365."
  }
}

variable "runtime_read_prefixes" {
  description = "Prefixes of the data bucket the READ-ONLY runtime policy may read. ASSUMPTION (to be aligned with the storage design): the runtime needs no raw/ and no logs/."
  type        = set(string)
  default     = ["curated/", "graph/", "semantic-context/", "reports/"]

  validation {
    condition     = length(var.runtime_read_prefixes) > 0 && length(setsubtract(var.runtime_read_prefixes, ["raw/", "curated/", "graph/", "semantic-context/", "reports/", "logs/"])) == 0
    error_message = "runtime_read_prefixes must be a non-empty subset of raw/, curated/, graph/, semantic-context/, reports/, logs/."
  }
}

# ---------------------------------------------------------------- DynamoDB (tier 2)

# Per-table key design. Single source: storage-engineer's
# modules/storage/src/main/scala/scholarchain/storage/dynamo/DynamoLayout.scala (final design,
# 2026-11-28). The default below mirrors it: string pk/sk on all six tables; ONE GSI,
# bySucceededContent on runLedger (partition key succeededContentKey (S), no sort key, projection
# ALL); TTL attribute expiresAtEpochSeconds on entityLinkCache and querySessions ONLY.
# The map keys are the storage configuration keys (core DynamoTablesConfig). A later change of
# the layout is an edit of this default (or a var-file override), not of the resource.
variable "dynamodb_tables" {
  description = "The six DynamoDB tables, keyed by storage configuration key. name_suffix is appended to scholarchain-<environment>-. ttl_attribute = null means TTL is off."
  type = map(object({
    name_suffix     = string
    hash_key        = optional(string, "pk")
    range_key       = optional(string, "sk")
    ttl_attribute   = optional(string)
    attribute_types = optional(map(string), {})
    global_secondary_indexes = optional(list(object({
      name            = string
      hash_key        = string
      range_key       = optional(string)
      projection_type = optional(string, "ALL")
    })), [])
  }))
  nullable = false

  default = {
    runLedger = {
      name_suffix = "run-ledger"
      global_secondary_indexes = [
        { name = "bySucceededContent", hash_key = "succeededContentKey" },
      ]
    }
    artifactRegistry  = { name_suffix = "artifact-registry" }
    evidence          = { name_suffix = "evidence" }
    entityLinkCache   = { name_suffix = "entity-link-cache", ttl_attribute = "expiresAtEpochSeconds" }
    querySessions     = { name_suffix = "query-sessions", ttl_attribute = "expiresAtEpochSeconds" }
    researcherMetrics = { name_suffix = "researcher-metrics" }
  }

  validation {
    condition     = toset(keys(var.dynamodb_tables)) == toset(["runLedger", "artifactRegistry", "evidence", "entityLinkCache", "querySessions", "researcherMetrics"])
    error_message = "dynamodb_tables must define exactly runLedger, artifactRegistry, evidence, entityLinkCache, querySessions and researcherMetrics."
  }

  validation {
    condition     = alltrue([for t in values(var.dynamodb_tables) : can(regex("^[a-z][a-z0-9-]{1,40}$", t.name_suffix))])
    error_message = "Each name_suffix must be lowercase letters, digits and hyphens (2-41 characters, starting with a letter)."
  }

  validation {
    condition     = length(distinct([for t in values(var.dynamodb_tables) : t.name_suffix])) == length(var.dynamodb_tables)
    error_message = "name_suffix values must be distinct."
  }

  validation {
    condition = alltrue(flatten([
      for t in values(var.dynamodb_tables) : [for ty in values(t.attribute_types) : contains(["S", "N", "B"], ty)]
    ]))
    error_message = "attribute_types values must be S, N or B."
  }

  validation {
    condition = alltrue(flatten([
      for t in values(var.dynamodb_tables) : [for g in t.global_secondary_indexes : contains(["ALL", "KEYS_ONLY"], g.projection_type)]
    ]))
    error_message = "GSI projection_type must be ALL or KEYS_ONLY (INCLUDE is not modelled here)."
  }
}

variable "dynamodb_point_in_time_recovery" {
  description = "Point-in-time recovery for the six tables. Default false: this is a bounded test environment holding only synthetic, reproducible test items (README.md, 'DynamoDB protection settings')."
  type        = bool
  default     = false
  nullable    = false
}

# ---------------------------------------------------------------- S3 Vectors (tier 3)

# No embedding model is assumed (Phase 8 chooses it). The dimension has NO default: the human sets
# it explicitly when tier 3 is enabled, and it (and the distance metric) MUST equal the values in
# the storage configuration the test runs with.
#
# Service facts below are from the orchestrator's documentation fact sheet of 2026-11-28
# (aws-docs-facts-20261128.md, section 4; an unreviewed record of the official S3 Vectors pages,
# not re-read by infra-engineer): dimension 1-4096; dataType float32 only; distance cosine or
# euclidean; at most 10 non-filterable metadata keys per index; index name 3-63 characters;
# IMMUTABLE after creation: name, dimension, distance metric, non-filterable metadata keys.
# Changing any of them here makes Terraform REPLACE the index, which deletes its vectors.
variable "vector_dimension" {
  description = "Vector dimension of every index (required when enable_s3_vectors = true; must equal the storage configuration). A small synthetic value such as 8 is enough for the bounded test. Immutable per index."
  type        = number
  default     = null

  validation {
    condition     = var.vector_dimension == null ? true : (var.vector_dimension >= 1 && var.vector_dimension <= 4096 && floor(var.vector_dimension) == var.vector_dimension)
    error_message = "vector_dimension must be a whole number from 1 to 4096."
  }

  validation {
    condition     = !var.enable_s3_vectors || var.vector_dimension != null
    error_message = "vector_dimension must be set explicitly when enable_s3_vectors = true (no embedding model is assumed)."
  }
}

variable "vector_data_type" {
  description = "Vector data type of every index."
  type        = string
  default     = "float32"

  validation {
    condition     = var.vector_data_type == "float32"
    error_message = "Only float32 is accepted (the only S3 Vectors data type)."
  }
}

variable "vector_distance_metric" {
  description = "Distance metric of every index (must equal the storage configuration). Immutable per index."
  type        = string
  default     = "cosine"

  validation {
    condition     = contains(["cosine", "euclidean"], var.vector_distance_metric)
    error_message = "vector_distance_metric must be cosine or euclidean."
  }
}

variable "vector_non_filterable_metadata_keys" {
  description = "Metadata keys stored but not filterable, for every index. Default: exactly the four keys of the final storage design. Immutable per index: changing the list replaces the index."
  type        = list(string)
  default     = ["textS3Uri", "textHash", "embeddingModel", "runId"]
  nullable    = false

  validation {
    condition     = length(var.vector_non_filterable_metadata_keys) <= 10 && length(distinct(var.vector_non_filterable_metadata_keys)) == length(var.vector_non_filterable_metadata_keys)
    error_message = "At most 10 distinct non-filterable metadata keys per index."
  }
}

# Optional per-index overrides, keyed by index name, for a later alignment with the Phase 8 model
# choice (for example a different dimension for paper-abstract-v1).
variable "vector_index_overrides" {
  description = "Per-index overrides of dimension, distance_metric and non_filterable_metadata_keys, keyed by one of the five index names."
  type = map(object({
    dimension                    = optional(number)
    distance_metric              = optional(string)
    non_filterable_metadata_keys = optional(list(string))
  }))
  default  = {}
  nullable = false

  validation {
    condition = length(setsubtract(keys(var.vector_index_overrides), [
      "researcher-profile-v1",
      "collaboration-community-v1",
      "paper-abstract-v1",
      "collaboration-path-v1",
      "topic-institution-summary-v1",
    ])) == 0
    error_message = "vector_index_overrides keys must be among the five fixed index names."
  }

  validation {
    condition = alltrue([
      for o in values(var.vector_index_overrides) :
      (o.dimension == null ? true : (o.dimension >= 1 && o.dimension <= 4096 && floor(o.dimension) == o.dimension)) &&
      (o.distance_metric == null ? true : contains(["cosine", "euclidean"], o.distance_metric))
    ])
    error_message = "Override dimension must be a whole number from 1 to 4096 and distance_metric cosine or euclidean."
  }
}

# ---------------------------------------------------------------- Neptune (tier 4)

variable "neptune_engine_version" {
  description = "Neptune engine version (required when enable_neptune = true). The human reads the available versions before the plan; no default is assumed."
  type        = string
  default     = null

  validation {
    condition     = var.neptune_engine_version == null ? true : can(regex("^[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+$", var.neptune_engine_version))
    error_message = "neptune_engine_version must have four numeric parts, for example 1.4.6.0."
  }

  validation {
    condition     = !var.enable_neptune || var.neptune_engine_version != null
    error_message = "neptune_engine_version must be set when enable_neptune = true."
  }
}

variable "neptune_instance_class" {
  description = "Neptune instance class. Only the two smallest burstable classes are accepted; anything larger is an expensive scale change that needs a reviewed change of this allowlist."
  type        = string
  default     = "db.t3.medium"

  validation {
    condition     = contains(["db.t3.medium", "db.t4g.medium"], var.neptune_instance_class)
    error_message = "Only db.t3.medium or db.t4g.medium is accepted for the bounded test."
  }
}

variable "neptune_skip_final_snapshot" {
  description = "true (default): no final snapshot at destroy. The test graph is synthetic and reloadable, and a final snapshot is an UNMANAGED billable leftover that Terraform does not delete."
  type        = bool
  default     = true
  nullable    = false
}

variable "neptune_vpc_cidr" {
  description = "CIDR of the isolated Neptune VPC (two /26 subnets are carved from it). No internet gateway and no NAT are created."
  type        = string
  default     = "10.71.0.0/24"

  validation {
    condition     = can(regex("^10\\.[0-9]{1,3}\\.[0-9]{1,3}\\.0/24$", var.neptune_vpc_cidr)) && try(cidrsubnet(var.neptune_vpc_cidr, 0, 0) == var.neptune_vpc_cidr, false)
    error_message = "neptune_vpc_cidr must be a canonical private /24 inside 10.0.0.0/8."
  }
}

variable "neptune_availability_zones" {
  description = "Exactly two availability zones for the Neptune subnet group."
  type        = list(string)
  default     = ["us-east-2a", "us-east-2b"]

  validation {
    condition     = length(var.neptune_availability_zones) == 2 && length(distinct(var.neptune_availability_zones)) == 2 && alltrue([for z in var.neptune_availability_zones : can(regex("^us-east-2[a-c]$", z))])
    error_message = "Give exactly two distinct us-east-2 availability zones."
  }
}

# ---------------------------------------------------------------- IAM

# By default the stack creates POLICIES only: no user, no access key, no principal role. To use
# them without an ad hoc CLI/console mutation, the human either enables the two test roles
# (enable_test_roles, below) or names EXISTING, human-managed IAM roles here and the stack
# attaches the policy to them. Empty (default) = no attachment.
variable "loader_policy_role_names" {
  description = "Names of existing human-managed IAM roles that get the loader / integration-test policy attached."
  type        = set(string)
  default     = []
  nullable    = false

  validation {
    condition     = alltrue([for n in var.loader_policy_role_names : can(regex("^[A-Za-z0-9+=,.@_-]{1,64}$", n))])
    error_message = "Role names only (not ARNs, no path)."
  }
}

variable "runtime_read_policy_role_names" {
  description = "Names of existing human-managed IAM roles that get the READ-ONLY runtime policy attached. Must not overlap loader_policy_role_names, or the role is not read-only."
  type        = set(string)
  default     = []
  nullable    = false

  validation {
    condition     = alltrue([for n in var.runtime_read_policy_role_names : can(regex("^[A-Za-z0-9+=,.@_-]{1,64}$", n))])
    error_message = "Role names only (not ARNs, no path)."
  }

  validation {
    condition     = length(setintersection(var.runtime_read_policy_role_names, var.loader_policy_role_names)) == 0
    error_message = "A role cannot get both the read-only and the loader policy."
  }
}

# querySessions and entityLinkCache are runtime-WRITTEN stores. The separate policy
# <prefix>-runtime-state-write (tier 2 only) grants PutItem on exactly those two tables. It is
# attached to NOTHING by default; attaching it is a later, separately approved security decision.
variable "runtime_state_write_policy_role_names" {
  description = "Names of existing human-managed IAM roles that get the runtime state-write policy (PutItem on querySessions and entityLinkCache only). Default empty = not attached. Ignored unless enable_dynamodb = true."
  type        = set(string)
  default     = []
  nullable    = false

  validation {
    condition     = alltrue([for n in var.runtime_state_write_policy_role_names : can(regex("^[A-Za-z0-9+=,.@_-]{1,64}$", n))])
    error_message = "Role names only (not ARNs, no path)."
  }

  validation {
    condition     = length(var.runtime_state_write_policy_role_names) == 0 || var.enable_dynamodb
    error_message = "runtime_state_write_policy_role_names needs enable_dynamodb = true."
  }
}

# ---------------------------------------------------------------- Neptune bulk-loader role fallbacks
#
# Two pre-reviewed FALLBACK switches for the Neptune bulk-loader SERVICE role (neptune.tf). Both
# default to the strict form. They exist so that, if the first bounded bulk load fails on one of
# two UNVERIFIED service behaviours, the human can relax exactly that point with a reviewed plan
# instead of waiting for a new authoring round while the hourly-billed cluster is up. Using either
# is a security change (human approval; record the reason).

variable "neptune_loader_trust_require_source_account" {
  description = "true (default): the bulk-loader role's trust policy requires aws:SourceAccount = this account (confused-deputy guard). false: FALLBACK only if Neptune cannot assume the role with the condition present (UNVERIFIED whether the service sends the key)."
  type        = bool
  default     = true
  nullable    = false
}

variable "neptune_loader_bucket_wide_list_fallback" {
  description = "false (default): the bulk-loader role may list graph/runs/ only and call no bucket-level read. true: FALLBACK that also allows unprefixed s3:ListBucket (which HeadBucket needs) and s3:GetBucketLocation on the data bucket, for the role and the S3 gateway endpoint. Object reads stay limited to graph/runs/. Use only if a load fails with an S3 access error (UNVERIFIED which bucket-level calls the loader makes)."
  type        = bool
  default     = false
  nullable    = false
}

# ---------------------------------------------------------------- Neptune client access path
#
# How a test client OUTSIDE the VPC reaches the cluster's HTTPS endpoint. Default "none": Tier 4 as
# in the first authoring round (cluster reachable from inside the VPC only; nothing can test it).
# Every other value adds resources and is a separate human decision (neptune_access.tf, README.md
# "Reaching Neptune"). IAM database authentication is ON in every mode.
variable "neptune_client_access" {
  description = "Client access path to Neptune: none (default) | ssm_port_forward (small SSM-managed instance + three interface endpoints; Neptune stays private) | public_endpoint (Neptune public endpoint, ingress from neptune_public_client_cidrs only; depends on OPEN FACTS in README.md)."
  type        = string
  default     = "none"
  nullable    = false

  validation {
    condition     = contains(["none", "ssm_port_forward", "public_endpoint"], var.neptune_client_access)
    error_message = "neptune_client_access must be none, ssm_port_forward or public_endpoint."
  }

  validation {
    condition     = var.neptune_client_access == "none" || var.enable_neptune
    error_message = "neptune_client_access other than none needs enable_neptune = true."
  }

  # Closure review N4. Documented (fact sheet round 2, neptune-public-endpoints.html): public
  # endpoints are "supported from Neptune engine release version 1.4.6.x".
  validation {
    condition = var.neptune_client_access != "public_endpoint" || try(
      (
        tonumber(split(".", var.neptune_engine_version)[0]) > 1 ||
        (tonumber(split(".", var.neptune_engine_version)[0]) == 1 && tonumber(split(".", var.neptune_engine_version)[1]) > 4) ||
        (tonumber(split(".", var.neptune_engine_version)[0]) == 1 && tonumber(split(".", var.neptune_engine_version)[1]) == 4 && tonumber(split(".", var.neptune_engine_version)[2]) >= 6)
      ),
      false,
    )
    error_message = "neptune_client_access = public_endpoint needs neptune_engine_version 1.4.6.0 or later (Neptune public endpoints are supported from engine release 1.4.6.x)."
  }
}

variable "neptune_ssm_instance_type" {
  description = "Instance type of the SSM port-forwarding host (ssm_port_forward only). Only the four smallest burstable types are accepted. The architecture (arm64 for t4g, x86_64 for t3) selects the Amazon Linux 2023 image."
  type        = string
  default     = "t4g.nano"
  nullable    = false

  validation {
    condition     = contains(["t4g.nano", "t4g.micro", "t3.nano", "t3.micro"], var.neptune_ssm_instance_type)
    error_message = "Only t4g.nano, t4g.micro, t3.nano or t3.micro is accepted for the port-forwarding host."
  }
}

# REQUIRED when neptune_client_access = "public_endpoint"; must stay unset otherwise. There is no
# usable default: null is rejected in that mode. (A variable with no default at all would be
# demanded for every plan, including a Tier 1 plan that has no Neptune.)
variable "neptune_public_client_cidrs" {
  description = "public_endpoint only: the one or two public IPv4 /32 addresses (the human's own client egress address) allowed to reach Neptune on 8182. No default. Never 0.0.0.0/0; only /32 is accepted."
  type        = list(string)
  default     = null

  validation {
    condition = var.neptune_public_client_cidrs == null ? true : (
      length(var.neptune_public_client_cidrs) >= 1 &&
      length(var.neptune_public_client_cidrs) <= 2 &&
      length(distinct(var.neptune_public_client_cidrs)) == length(var.neptune_public_client_cidrs) &&
      alltrue([
        for c in var.neptune_public_client_cidrs :
        can(regex("^([0-9]{1,3}\\.){3}[0-9]{1,3}/32$", c)) && can(cidrhost(c, 0)) && !startswith(c, "0.")
      ])
    )
    error_message = "neptune_public_client_cidrs must be one or two distinct IPv4 /32 CIDRs (no range, never 0.0.0.0/0)."
  }

  validation {
    condition     = (var.neptune_client_access == "public_endpoint") == (var.neptune_public_client_cidrs != null)
    error_message = "neptune_public_client_cidrs must be set when neptune_client_access = public_endpoint, and only then."
  }
}

# ---------------------------------------------------------------- test roles

variable "enable_test_roles" {
  description = "Create the two bounded-test roles (test-loader, test-runtime-read), assumable only by test_role_trusted_principal_arn. Default OFF. A security change: needs human approval of the plan."
  type        = bool
  default     = false
  nullable    = false
}

# REQUIRED when enable_test_roles = true; no usable default (null is rejected then).
variable "test_role_trusted_principal_arn" {
  description = "The ONE IAM principal (role or user ARN in expected_account_id) allowed to assume the test roles. Supplied by the human; no default. Not the account root, no wildcard. For IAM Identity Center this is the AWSReservedSSO_... role ARN including its path."
  type        = string
  default     = null

  validation {
    condition = var.test_role_trusted_principal_arn == null ? true : (
      can(regex("^arn:aws:iam::[0-9]{12}:(role|user)/[A-Za-z0-9+=,.@_/-]{1,512}$", var.test_role_trusted_principal_arn)) &&
      startswith(var.test_role_trusted_principal_arn, "arn:aws:iam::${var.expected_account_id}:")
    )
    error_message = "test_role_trusted_principal_arn must be an IAM role or user ARN in expected_account_id (not root, no wildcard, no other account)."
  }

  validation {
    condition     = var.enable_test_roles == (var.test_role_trusted_principal_arn != null)
    error_message = "test_role_trusted_principal_arn must be set when enable_test_roles = true, and only then."
  }
}

# Maximum session duration of BOTH test roles (closure review N3).
#   Lower bound 3600: IAM's minimum for a role.
#   Upper bound 14400 (4 h), far below IAM's 43200: the storage loader bounds one load at 30
#   minutes and each live suite at under 8 minutes (modules/storage LIVE-INTEGRATION.md and
#   LoadModel), so 4 h covers a J5 end-to-end load with bulk-load polling and the four suites
#   several times over. A longer-lived test credential is a larger exposure for no stated need; a
#   higher bound is a reviewed change of this validation.
# This is the MAXIMUM a caller may request; the caller still passes its own duration. A caller
# that is itself an assumed-role session is expected to be capped at one hour whatever this value
# is (role chaining; OPEN FACT in README.md until read from the IAM User Guide).
variable "test_role_max_session_seconds" {
  description = "Maximum session duration, in seconds, of the two test roles. Default 3600 (IAM's minimum). 3600 to 14400 in whole seconds. Values above 3600 are usable only by a non-chained caller."
  type        = number
  default     = 3600
  nullable    = false

  validation {
    condition     = var.test_role_max_session_seconds >= 3600 && var.test_role_max_session_seconds <= 14400 && floor(var.test_role_max_session_seconds) == var.test_role_max_session_seconds
    error_message = "test_role_max_session_seconds must be a whole number from 3600 to 14400 (1 h to 4 h)."
  }
}

# ---------------------------------------------------------------- runtime controls

# REQUIRED when enable_neptune = true; no usable default (null is rejected then). It may be set
# while Tier 4 is off (it is then ignored), so one var-file serves every tier.
# The value is NOT required to be in the future: a later plan (for example the teardown) must
# still validate after the deadline has passed. Whether a schedule created with a past time fires
# is an OPEN FACT (README.md); set a future time.
variable "neptune_stop_deadline_utc" {
  description = "UTC instant, written YYYY-MM-DDTHH:MM:SS with no zone suffix, at which the one-time schedules STOP the Neptune cluster and the SSM port-forwarding host. Required when enable_neptune = true; no default. Stop is non-destructive and is not a teardown."
  type        = string
  default     = null

  validation {
    condition = var.neptune_stop_deadline_utc == null ? true : (
      can(regex("^20[0-9]{2}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}$", var.neptune_stop_deadline_utc)) &&
      can(formatdate("YYYY", "${var.neptune_stop_deadline_utc}Z"))
    )
    error_message = "neptune_stop_deadline_utc must be a real UTC date-time written YYYY-MM-DDTHH:MM:SS (no zone suffix, no fraction)."
  }

  validation {
    condition     = !var.enable_neptune || var.neptune_stop_deadline_utc != null
    error_message = "neptune_stop_deadline_utc must be set when enable_neptune = true (the unattended stop deadline has no default)."
  }
}

variable "enable_budget" {
  description = "Create one account-wide monthly AWS Budgets cost budget with e-mail notifications. Default OFF. A notification only: it enforces nothing and its data lags."
  type        = bool
  default     = false
  nullable    = false
}

# REQUIRED when enable_budget = true; no usable default.
variable "budget_limit_usd" {
  description = "Monthly budget limit in USD (enable_budget only). Supplied by the human; no default. Greater than 0 and at most 1000."
  type        = number
  default     = null

  validation {
    condition     = var.budget_limit_usd == null ? true : (var.budget_limit_usd > 0 && var.budget_limit_usd <= 1000)
    error_message = "budget_limit_usd must be greater than 0 and at most 1000."
  }

  validation {
    condition     = var.enable_budget == (var.budget_limit_usd != null)
    error_message = "budget_limit_usd must be set when enable_budget = true, and only then."
  }
}

# REQUIRED when enable_budget = true; NO default address. Pass it with -var or an out-of-repo
# var-file; never commit it. It is stored in the (human-held) state like any other argument.
variable "budget_notification_email" {
  description = "The one e-mail address that receives the budget notifications (enable_budget only). Supplied by the human; no default."
  type        = string
  default     = null

  validation {
    condition     = var.budget_notification_email == null ? true : can(regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$", var.budget_notification_email))
    error_message = "budget_notification_email must be one plain e-mail address."
  }

  validation {
    condition     = var.enable_budget == (var.budget_notification_email != null)
    error_message = "budget_notification_email must be set when enable_budget = true, and only then."
  }
}
