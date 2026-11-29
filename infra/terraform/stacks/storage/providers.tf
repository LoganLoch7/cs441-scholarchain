provider "aws" {
  region = var.region

  # Refuse to operate on any account other than the expected one.
  allowed_account_ids = [var.expected_account_id]

  # Cost-allocation and cleanup tags on every taggable resource.
  default_tags {
    tags = local.common_tags
  }
}
