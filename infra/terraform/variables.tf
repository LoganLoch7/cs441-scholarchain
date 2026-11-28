# Input variables. Values for a plan come from a var-file (see p6-emr-validation.tfvars) plus
# `-var expected_account_id=...`, which scripts/plan.sh takes from SCHOLARCHAIN_EXPECTED_ACCOUNT_ID.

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
  description = "AWS region (HA63: us-east-2 only)."
  type        = string
  default     = "us-east-2"

  validation {
    condition     = var.region == "us-east-2"
    error_message = "Only us-east-2 is approved (HA63)."
  }
}

# Planning environment name. This is NOT an approved deployment environment: open item O2
# (approved deployment environments for scripts/deploy.sh, smoke-test.sh, rollback.sh) is NOT
# closed by this value. It only names the human-gated Phase 6 validation stack.
variable "environment" {
  description = "Planning environment name (HA63: p6-emr-validation only; O2 remains open)."
  type        = string

  validation {
    condition     = var.environment == "p6-emr-validation"
    error_message = "Only the planning environment p6-emr-validation is accepted (HA63). O2 is not closed."
  }
}

# Release label chosen by the human (HA63). Its availability in us-east-2 (Ohio) is UNVERIFIED:
# before apply the human checks it, e.g. with
#   aws emr-serverless list-release-labels --region us-east-2
# and does NOT switch to another label (e.g. emr-spark-8.2.0) without a new human decision.
variable "release_label" {
  description = "EMR Serverless release label (HA63 default emr-spark-8.1.0; Ohio availability UNVERIFIED, human pre-apply check)."
  type        = string
  default     = "emr-spark-8.1.0"

  validation {
    condition     = var.release_label == "emr-spark-8.1.0"
    error_message = "Only emr-spark-8.1.0 is approved (HA63); another label needs a new human decision."
  }
}
