# ScholarChain Phase 6 EMR Serverless validation stack (human authorization HA63, 2026-11-20).
#
# Author: infra-engineer. Nothing in this directory has been initialised, validated, planned or
# applied by an agent. `terraform init` (provider download), `plan` and `apply` are human-gated;
# see README.md in this directory for the exact sequence.
#
# Provider version: the constraint below is deliberately bounded. The EXACT provider version is
# fixed by the committed .terraform.lock.hcl, which is produced at the human's first, separately
# approved `terraform init`. Before that init the human checks in the Terraform Registry
# documentation of the locked hashicorp/aws version that every argument used in this directory
# exists (each argument that could not be verified at authoring time is marked "UNVERIFIED" in a
# comment next to it).
#
# State: local backend only. The state path MUST be outside the repository and is chosen by the
# human at init time with a partial backend configuration, for example
#   terraform -chdir=infra/terraform init -backend-config="path=/ABSOLUTE/OUTSIDE/REPO/p6-emr-validation.tfstate"
# Never commit state. The local backend's partial `path` configuration is UNVERIFIED for the
# installed Terraform version; the human confirms it at init (scripts/plan.sh refuses to run when
# a terraform.tfstate exists in this directory).

terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = ">= 6.0, < 7.0"
    }
  }

  backend "local" {}
}
