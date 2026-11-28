locals {
  # Names are derived, never hard-coded per account. The scripts under scripts/ derive the SAME
  # names from SCHOLARCHAIN_EXPECTED_ACCOUNT_ID; change both together.
  #   bucket:      scholarchain-<environment>-<account>-<region>  (53 chars, < 63)
  #   application: scholarchain-<environment>                     (matches scholarchain-p6-*)
  #   role:        scholarchain-<environment>-runtime
  name_prefix      = "scholarchain-${var.environment}"
  bucket_name      = "${local.name_prefix}-${var.expected_account_id}-${var.region}"
  application_name = local.name_prefix
  runtime_role     = "${local.name_prefix}-runtime"

  # Exact S3 prefixes (HA63). Each ends in "/" so a key match never crosses into a sibling prefix.
  prefix_artifacts   = "artifacts/"
  prefix_inputs      = "inputs/"
  prefix_outputs     = "outputs/"
  prefix_checkpoints = "checkpoints/"
  prefix_logs        = "logs/"

  common_tags = {
    Project     = "ScholarChain"
    Environment = var.environment
    Phase       = "6"
    ManagedBy   = "terraform"
    CostBudget  = "ScholarChain-Project-25"
  }
}
