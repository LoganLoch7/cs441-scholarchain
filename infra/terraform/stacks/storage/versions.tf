# ScholarChain Phase 7 storage test stack (`p7-storage-test`).
#
# Human architect decision 2026-11-28: OFFLINE Terraform authoring only. Nothing in this directory
# has been planned or applied. No AWS call, credential access, cloud loading, deployment or
# spending is authorized by that decision. `terraform init`, `plan`, `apply` and `destroy` are
# human-run (README.md in this directory).
#
# This is a SEPARATE root module with its OWN state. It does not read, import or modify the
# accepted Phase 6 root module (infra/terraform/*.tf) or its state.
#
# Provider version: same major line as the accepted root (hashicorp/aws 6.x). The lower bound is
# 6.73.0 because the provisional Phase 6 runtime stack recorded that `aws_s3vectors_vector_bucket`,
# `aws_s3vectors_index` and the DynamoDB GSI `key_schema` block exist in that version. The EXACT
# version is fixed by the .terraform.lock.hcl that `terraform init` writes; commit that file.
#
# State: local backend only. The state path MUST be outside the repository and is chosen by the
# human at init time with a partial backend configuration (README.md). Never commit state.

terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = ">= 6.73.0, < 7.0"
    }
  }

  backend "local" {}
}
