#!/usr/bin/env bash
# scripts/plan.sh - fmt-check, validate and plan the Phase 6 EMR Serverless stack (HA63).
#
# Author: infra-engineer. Execution authority (O4): infra-engineer (non-destructive, settings
# `ask` confirmation) or a human. It NEVER applies, destroys, imports or touches state other than
# the read-only refresh that `terraform plan` performs.
#
# Requires a prior HUMAN-approved `terraform init` with the state path outside the repository
# (infra/terraform/README.md). Refuses -destroy and every extra argument.
#
# Preflight: `aws sts get-caller-identity` must report SCHOLARCHAIN_EXPECTED_ACCOUNT_ID, and the
# region is forced to us-east-2. Never prints credentials; no `set -x`.

set -euo pipefail
umask 077

readonly PROG="plan.sh"
readonly REQUIRED_ENVIRONMENT="p6-emr-validation"
readonly REQUIRED_REGION="us-east-2"

usage() {
  cat <<EOF
Usage: scripts/$PROG <environment> <var-file> <new-plan-file>

  <environment>    must be exactly: $REQUIRED_ENVIRONMENT
  <var-file>       Terraform var-file (e.g. infra/terraform/p6-emr-validation.tfvars)
  <new-plan-file>  plan output path; must not exist and must be outside the repository.
                   Also written next to it: <plan>.log, <plan>.json, <plan>.summary.txt

Required environment variable:
  SCHOLARCHAIN_EXPECTED_ACCOUNT_ID   12-digit AWS account id (passed as -var expected_account_id)

Exit codes: 0 plan has no destroy/replace; 2 usage; 3 plan contains destroys or replacements
(human review required); 1 any other failure. Nothing is ever applied.
EOF
}

die() {
  printf '%s: ERROR: %s\n' "$PROG" "$*" >&2
  exit 1
}

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || die "required command not found: $1"
}

if [[ $# -ne 3 ]]; then
  usage >&2
  exit 2
fi
for a in "$@"; do
  case "$a" in
    -destroy | --destroy | -destroy=* | --destroy=*) die "-destroy is refused by this script" ;;
  esac
done
if [[ "$1" != "$REQUIRED_ENVIRONMENT" ]]; then
  usage >&2
  die "environment must be '$REQUIRED_ENVIRONMENT' (got '$1'); refusing"
fi

for c in terraform aws jq realpath tee; do require_cmd "$c"; done

# Extra CLI arguments injected through the environment (e.g. TF_CLI_ARGS_plan=-destroy) are refused.
for v in TF_CLI_ARGS TF_CLI_ARGS_plan TF_CLI_ARGS_validate TF_CLI_ARGS_fmt TF_CLI_ARGS_show TF_DATA_DIR TF_WORKSPACE; do
  if [[ -n "${!v:-}" ]]; then die "environment variable $v is set; unset it (refusing injected arguments)"; fi
done
while IFS= read -r name; do
  if [[ "$name" == TF_VAR_* ]]; then
    die "$name is set; unset every TF_VAR_* (inputs come only from the var-file and SCHOLARCHAIN_EXPECTED_ACCOUNT_ID)"
  fi
done < <(compgen -e)

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
readonly REPO_ROOT
readonly TF_DIR="$REPO_ROOT/infra/terraform"

VAR_FILE="$(realpath -e -- "$2")" || die "var-file not found: $2"
[[ -f "$VAR_FILE" ]] || die "var-file is not a regular file: $VAR_FILE"
PLAN_FILE="$(realpath -m -- "$3")"
if [[ "$PLAN_FILE" == "$REPO_ROOT" || "$PLAN_FILE" == "$REPO_ROOT"/* ]]; then
  die "plan file must be outside the repository: $PLAN_FILE"
fi
[[ ! -e "$PLAN_FILE" ]] || die "plan file already exists: $PLAN_FILE"
[[ -d "$(dirname "$PLAN_FILE")" ]] || die "directory of the plan file does not exist"

# Prior human init required; state must not live in the repository.
[[ -d "$TF_DIR/.terraform" ]] || die "no $TF_DIR/.terraform: the human-approved 'terraform init' has not been run"
[[ -f "$TF_DIR/.terraform.lock.hcl" ]] || die "no .terraform.lock.hcl: the human-approved 'terraform init' has not been run"
for f in "$TF_DIR"/terraform.tfstate "$TF_DIR"/terraform.tfstate.backup "$TF_DIR"/*.tfstate; do
  [[ ! -e "$f" ]] || die "state file inside the repository ($f); re-init with an outside backend path"
done

ACCOUNT_ID="${SCHOLARCHAIN_EXPECTED_ACCOUNT_ID:-}"
[[ "$ACCOUNT_ID" =~ ^[0-9]{12}$ ]] || die "SCHOLARCHAIN_EXPECTED_ACCOUNT_ID must be set to a 12-digit account id"

# Region: refuse a contradicting setting, then force us-east-2.
for v in AWS_REGION AWS_DEFAULT_REGION; do
  if [[ -n "${!v:-}" && "${!v}" != "$REQUIRED_REGION" ]]; then
    die "$v is '${!v}', expected $REQUIRED_REGION"
  fi
done
export AWS_REGION="$REQUIRED_REGION" AWS_DEFAULT_REGION="$REQUIRED_REGION" AWS_PAGER=""

CALLER_ACCOUNT="$(aws sts get-caller-identity --region "$REQUIRED_REGION" --query Account --output text)" ||
  die "aws sts get-caller-identity failed"
[[ "$CALLER_ACCOUNT" == "$ACCOUNT_ID" ]] ||
  die "caller account $CALLER_ACCOUNT does not equal SCHOLARCHAIN_EXPECTED_ACCOUNT_ID"
printf '%s: preflight OK (account matches, region %s)\n' "$PROG" "$REQUIRED_REGION"

printf '%s: terraform fmt -check -recursive\n' "$PROG"
terraform -chdir="$TF_DIR" fmt -check -recursive -diff

printf '%s: terraform validate\n' "$PROG"
terraform -chdir="$TF_DIR" validate -no-color

printf '%s: terraform plan -> %s\n' "$PROG" "$PLAN_FILE"
terraform -chdir="$TF_DIR" plan \
  -input=false \
  -lock=true \
  -no-color \
  -var-file="$VAR_FILE" \
  -var "expected_account_id=$ACCOUNT_ID" \
  -out="$PLAN_FILE" 2>&1 | tee "$PLAN_FILE.log"

terraform -chdir="$TF_DIR" show -json "$PLAN_FILE" >"$PLAN_FILE.json"

# Count actions. A replacement is ["delete","create"] or ["create","delete"].
jq -r '
  [.resource_changes // [] | .[] | .change.actions] as $a
  | "add=\([$a[] | select(. == ["create"])] | length)",
    "change=\([$a[] | select(. == ["update"])] | length)",
    "destroy=\([$a[] | select(. == ["delete"])] | length)",
    "replace=\([$a[] | select((index("delete") != null) and (index("create") != null))] | length)"
' "$PLAN_FILE.json" >"$PLAN_FILE.summary.txt"

jq -r '.resource_changes // [] | .[]
  | select(.change.actions | index("delete") != null)
  | "destroy-or-replace: \(.address) \(.change.actions | join(","))"' \
  "$PLAN_FILE.json" >>"$PLAN_FILE.summary.txt"

printf '%s: plan summary (%s):\n' "$PROG" "$PLAN_FILE.summary.txt"
cat "$PLAN_FILE.summary.txt"

if grep -q '^destroy-or-replace:' "$PLAN_FILE.summary.txt"; then
  printf '%s: plan contains destroys or replacements: human review required\n' "$PROG" >&2
  exit 3
fi
printf '%s: plan written; NOT applied. A human reviews and applies it.\n' "$PROG"
