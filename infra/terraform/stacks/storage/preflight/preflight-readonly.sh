#!/usr/bin/env bash
# ScholarChain Phase 7 storage test stack (p7-storage-test): READ-ONLY preflight.
#
# WHO RUNS IT: a HUMAN, in their own terminal, with their own AWS credentials, BEFORE anything of
# this stack is created. No agent runs this script. Authored offline by infra-engineer and never
# executed by its author: every command below is UNVERIFIED until the human's first run.
#
# WHAT IT DOES
#   - calls only read / list / describe / get AWS operations (the exact list is in README.md of
#     the stack, "Read-only preflight", with a minimal IAM policy);
#   - creates, modifies and deletes nothing in AWS;
#   - prints to standard output only; writes no file, uses no temporary file, no here-document
#     and no here-string;
#   - prints no credential and no secret: it never reads or prints credential variables, files or
#     the environment. The ONLY identity data it prints is the caller's account id and caller
#     ARN (identifiers, not secrets; the ARN may contain a session name), announced in the first
#     output line;
#   - calls no per-request-priced management API: no Cost Explorer. The Price List Query API
#     calls are made ONLY with --with-pricing, because their being free of charge was not
#     confirmed from documentation by the author (README.md, OPEN FACTS). Two calls are ordinary
#     storage-service requests: ONE S3 HeadBucket (billed like any S3 request, a fraction of a
#     cent per 1,000) and ONE S3 Vectors ListVectorBuckets (request price not confirmed);
#   Local tools: `terraform version` is run with CHECKPOINT_DISABLE=1 so that it does not
#   contact HashiCorp's checkpoint service or write its cache under the user's Terraform
#   directory. "Writes no file" is a statement about THIS SCRIPT: it has no file redirect.
#   Outside this script's control: the AWS CLI itself may refresh its own sign-in cache files
#   while it resolves credentials, exactly as for any other CLI command.
#
# USAGE
#   preflight-readonly.sh <expected-account-id> <region> [--az=<zone>] [--no-ssm] [--with-pricing]
#     <expected-account-id>  12 digits; the only account this stack may touch
#     <region>               us-east-2 (the only approved region)
#     --az=<zone>            zone of the SSM port-forwarding host (default: <region>a)
#     --no-ssm               the ssm_port_forward access mode is NOT planned: its checks
#                            (Session Manager plugin, t4g.nano offering, image parameter) are
#                            reported as INFO instead of FAIL
#     --with-pricing         also read the two missing list rates (EC2 t4g.nano, EBS gp3)
#
# OUTPUT: one line per check, starting with PASS, FAIL or INFO.
# EXIT:   0 if no check FAILED; 1 if at least one FAILED; 2 on a usage error.
# A check that could not be carried out (missing permission, missing CLI command) is a FAIL:
# "not checked" is never reported as PASS.

set -euo pipefail
set +x
IFS=$' \t\n'

readonly ENVIRONMENT="p7-storage-test"
readonly PREFIX="scholarchain-${ENVIRONMENT}"
readonly SSM_INSTANCE_TYPE="t4g.nano"
readonly AMI_PARAMETER="/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64"
readonly NEPTUNE_CLASSES="db.t3.medium db.t4g.medium"

FAILS=0

pass() { printf 'PASS  %s\n' "$*"; }
info() { printf 'INFO  %s\n' "$*"; }
fail() {
  printf 'FAIL  %s\n' "$*"
  FAILS=$((FAILS + 1))
}

usage() {
  printf 'usage: %s <expected-account-id> <region> [--az=<zone>] [--no-ssm] [--with-pricing]\n' "${0##*/}"
  printf 'Read-only preflight of the ScholarChain %s stack. Prints to stdout only.\n' "$ENVIRONMENT"
}

# One line, no tabs or line breaks, at most 300 characters.
one_line() {
  local text
  text=$(printf '%s' "$1" | tr '\n\t\r' '   ')
  printf '%s' "${text:0:300}"
}

# Every AWS call goes through this function: fixed region, no pager, text output.
awsro() {
  aws --region "$REGION" --no-cli-pager --output text "$@"
}

# expect_none <label> <aws arguments...>
# PASS when the call succeeds and returns nothing; FAIL when it returns something (the resource
# already exists) or when the call itself fails (not checked).
expect_none() {
  local label=$1
  shift
  local out rc=0
  out=$(awsro "$@" 2>&1) || rc=$?
  if ((rc != 0)); then
    fail "${label}: could NOT be checked (aws exit ${rc}): $(one_line "$out")"
  elif [[ -z ${out//[[:space:]]/} || $out == "None" ]]; then
    pass "${label}: none found"
  else
    fail "${label}: ALREADY EXISTS: $(one_line "$out")"
  fi
}

# ---------------------------------------------------------------- arguments

if (($# < 2)); then
  usage
  exit 2
fi

readonly EXPECTED_ACCOUNT=$1
readonly REGION=$2
shift 2

AZ="${REGION}a"
PLAN_SSM=1
WITH_PRICING=0
for arg in "$@"; do
  case "$arg" in
    --az=*) AZ=${arg#--az=} ;;
    --no-ssm) PLAN_SSM=0 ;;
    --with-pricing) WITH_PRICING=1 ;;
    *)
      usage
      exit 2
      ;;
  esac
done
readonly AZ PLAN_SSM WITH_PRICING

if [[ ! $EXPECTED_ACCOUNT =~ ^[0-9]{12}$ ]]; then
  printf 'expected-account-id must be exactly 12 digits\n'
  exit 2
fi
if [[ ! $REGION =~ ^[a-z]{2}(-[a-z]+)+-[0-9]$ ]]; then
  printf 'region does not look like an AWS region name\n'
  exit 2
fi
# The zone must have the full zone shape (so it can never begin with "-" and be read by the AWS
# CLI as an option) AND belong to the given region.
if [[ ! $AZ =~ ^[a-z]{2}(-[a-z]+)+-[0-9][a-z]$ ]]; then
  printf 'zone does not look like an availability zone name (for example us-east-2a)\n'
  exit 2
fi
if [[ ${AZ:0:${#REGION}} != "$REGION" || ${#AZ} -ne $((${#REGION} + 1)) ]]; then
  printf 'zone must be a zone of the given region (the region name followed by one letter)\n'
  exit 2
fi

readonly BUCKET="${PREFIX}-${EXPECTED_ACCOUNT}-${REGION}"

# A check that matters only for the ssm_port_forward access mode.
ssm_fail() {
  if ((PLAN_SSM == 1)); then
    fail "$*"
  else
    info "(--no-ssm) $*"
  fi
}

info "NOTICE: this output shows the caller's account id and caller ARN and no other identity data; the ARN may contain a session name (for example a sign-in name or e-mail address). Review before sharing the output"
info "ScholarChain ${ENVIRONMENT} read-only preflight; region ${REGION}; zone ${AZ}; nothing is created, changed or written"
if ((WITH_PRICING == 1)); then
  info "NOTICE: --with-pricing calls the Price List Query API (pricing:GetProducts) twice; whether those calls are free of charge is UNCONFIRMED (no documentation page read says so)"
fi

# ---------------------------------------------------------------- 1. tools (local, no AWS call)

if ! command -v aws >/dev/null 2>&1; then
  fail "tools: aws CLI not found; nothing else can be checked"
  printf 'RESULT  %s check(s) FAILED\n' "$FAILS"
  exit 1
fi
aws_version=$(aws --version 2>&1 || true)
if [[ $aws_version == aws-cli/2.* ]]; then
  pass "tools: $(one_line "$aws_version")"
else
  fail "tools: AWS CLI version 2 expected, found: $(one_line "$aws_version")"
fi

# The stack's versions.tf requires Terraform >= 1.10.0, < 2.0.0.
# CHECKPOINT_DISABLE=1 (for this one command only): without it `terraform version` may contact
# HashiCorp's checkpoint service and write its cache under the user's Terraform directory.
if command -v terraform >/dev/null 2>&1; then
  tf_rc=0
  tf_out=$(CHECKPOINT_DISABLE=1 terraform version 2>&1) || tf_rc=$?
  tf_version=${tf_out%%$'\n'*}
  if ((tf_rc != 0)); then
    fail "tools: 'terraform version' failed (exit ${tf_rc}): $(one_line "$tf_version")"
  elif [[ $tf_version =~ ^Terraform\ v([0-9]+)\.([0-9]+)\.([0-9]+) ]]; then
    tf_major=${BASH_REMATCH[1]}
    tf_minor=${BASH_REMATCH[2]}
    if ((10#$tf_major == 1 && 10#$tf_minor >= 10)); then
      pass "tools: $(one_line "$tf_version") satisfies the stack's requirement >= 1.10.0, < 2.0.0"
    else
      fail "tools: $(one_line "$tf_version") does NOT satisfy the stack's requirement >= 1.10.0, < 2.0.0"
    fi
  else
    fail "tools: Terraform version not recognised in: $(one_line "$tf_version")"
  fi
else
  fail "tools: terraform not found"
fi

if command -v session-manager-plugin >/dev/null 2>&1; then
  smp_version=$(session-manager-plugin --version 2>&1 | head -n 1 || true)
  pass "tools: Session Manager plugin $(one_line "$smp_version")"
else
  ssm_fail "tools: Session Manager plugin not found (needed only for neptune_client_access = ssm_port_forward)"
fi

# ---------------------------------------------------------------- 2. identity and region

identity_rc=0
identity=$(awsro sts get-caller-identity --query '[Account,Arn]' 2>&1) || identity_rc=$?
if ((identity_rc != 0)); then
  fail "identity: sts get-caller-identity failed (aws exit ${identity_rc}): $(one_line "$identity")"
  printf 'RESULT  %s check(s) FAILED (no usable identity; remaining checks skipped)\n' "$FAILS"
  exit 1
fi
caller_account=$(printf '%s' "$identity" | awk '{print $1}')
caller_arn=$(printf '%s' "$identity" | awk '{print $2}')

if [[ $caller_account == "$EXPECTED_ACCOUNT" ]]; then
  pass "identity: caller account equals the expected account ${EXPECTED_ACCOUNT}"
else
  fail "identity: caller account ${caller_account} is NOT the expected account ${EXPECTED_ACCOUNT}"
  printf 'RESULT  %s check(s) FAILED (wrong account; remaining checks skipped)\n' "$FAILS"
  exit 1
fi
info "identity: caller ARN ${caller_arn}"
case "$caller_arn" in
  *:assumed-role/*)
    info "identity: the caller is an ASSUMED-ROLE session. Assuming a test role from it is role chaining: the test-role session is limited to ONE HOUR (documented IAM rule) whatever test_role_max_session_seconds is; a longer requested duration fails (README, 'Credential lifetime')"
    ;;
  *:user/*)
    info "identity: the caller is an IAM user (not chained): a test-role session may last up to test_role_max_session_seconds"
    ;;
  *:root)
    fail "identity: the caller is the account ROOT user; use an IAM identity"
    ;;
  *)
    info "identity: caller kind not recognised from the ARN; check role chaining by hand"
    ;;
esac

if [[ $REGION == "us-east-2" ]]; then
  pass "region: ${REGION} is the approved region"
else
  fail "region: ${REGION} is not the approved region us-east-2"
fi

az_rc=0
az_state=$(awsro ec2 describe-availability-zones --zone-names "$AZ" --query 'AvailabilityZones[].State' 2>&1) || az_rc=$?
if ((az_rc == 0)) && [[ $az_state == "available" ]]; then
  pass "region: zone ${AZ} is available"
else
  fail "region: zone ${AZ} not available or not checked: $(one_line "$az_state")"
fi

# ---------------------------------------------------------------- 3. nothing of this stack exists yet

# S3 data bucket: HeadBucket answers 404 when no such bucket exists anywhere.
bucket_rc=0
bucket_out=$(awsro s3api head-bucket --bucket "$BUCKET" 2>&1) || bucket_rc=$?
if ((bucket_rc == 0)); then
  fail "exists: S3 bucket ${BUCKET} ALREADY EXISTS and is accessible"
elif [[ $bucket_out == *"(404)"* || $bucket_out == *"Not Found"* ]]; then
  pass "exists: S3 bucket ${BUCKET}: none found"
else
  fail "exists: S3 bucket ${BUCKET}: not 'absent' (403 = the name is taken by another account, or the check is not permitted): $(one_line "$bucket_out")"
fi

expect_none "exists: DynamoDB tables named ${PREFIX}-*" \
  dynamodb list-tables --query "TableNames[?starts_with(@, '${PREFIX}')]"

expect_none "exists: S3 Vectors buckets named ${PREFIX}*" \
  s3vectors list-vector-buckets --query "vectorBuckets[?starts_with(vectorBucketName, '${PREFIX}')].vectorBucketName"

expect_none "exists: Neptune clusters named ${PREFIX}*" \
  neptune describe-db-clusters --query "DBClusters[?starts_with(DBClusterIdentifier, '${PREFIX}')].DBClusterIdentifier"

expect_none "exists: Neptune instances named ${PREFIX}*" \
  neptune describe-db-instances --query "DBInstances[?starts_with(DBInstanceIdentifier, '${PREFIX}')].DBInstanceIdentifier"

expect_none "exists: Neptune subnet groups named ${PREFIX}*" \
  neptune describe-db-subnet-groups --query "DBSubnetGroups[?starts_with(DBSubnetGroupName, '${PREFIX}')].DBSubnetGroupName"

expect_none "exists: Neptune cluster snapshots of ${PREFIX}* (manual and automated)" \
  neptune describe-db-cluster-snapshots --query "DBClusterSnapshots[?starts_with(DBClusterIdentifier, '${PREFIX}')].DBClusterSnapshotIdentifier"

expect_none "exists: VPCs tagged Environment=${ENVIRONMENT}" \
  ec2 describe-vpcs --filters "Name=tag:Environment,Values=${ENVIRONMENT}" --query 'Vpcs[].VpcId'

expect_none "exists: VPC endpoints tagged Environment=${ENVIRONMENT}" \
  ec2 describe-vpc-endpoints --filters "Name=tag:Environment,Values=${ENVIRONMENT}" --query 'VpcEndpoints[].VpcEndpointId'

expect_none "exists: EC2 instances tagged Environment=${ENVIRONMENT} (not terminated)" \
  ec2 describe-instances \
  --filters "Name=tag:Environment,Values=${ENVIRONMENT}" "Name=instance-state-name,Values=pending,running,stopping,stopped" \
  --query 'Reservations[].Instances[].InstanceId'

expect_none "exists: IAM roles named ${PREFIX}-*" \
  iam list-roles --query "Roles[?starts_with(RoleName, '${PREFIX}')].RoleName"

expect_none "exists: IAM customer-managed policies named ${PREFIX}-*" \
  iam list-policies --scope Local --query "Policies[?starts_with(PolicyName, '${PREFIX}')].PolicyName"

expect_none "exists: IAM instance profiles named ${PREFIX}-*" \
  iam list-instance-profiles --query "InstanceProfiles[?starts_with(InstanceProfileName, '${PREFIX}')].InstanceProfileName"

expect_none "exists: EventBridge Scheduler schedules named ${PREFIX}-*" \
  scheduler list-schedules --name-prefix "$PREFIX" --query 'Schedules[].Name'

expect_none "exists: AWS Budgets budgets named ${PREFIX}-*" \
  budgets describe-budgets --account-id "$EXPECTED_ACCOUNT" --query "Budgets[?starts_with(BudgetName, '${PREFIX}')].BudgetName"

expect_none "exists: any resource tagged Environment=${ENVIRONMENT} (tag sweep; sees taggable, tagged resources only)" \
  resourcegroupstaggingapi get-resources --tag-filters "Key=Environment,Values=${ENVIRONMENT}" --query 'ResourceTagMappingList[].ResourceARN'

# ---------------------------------------------------------------- 4. Neptune availability

engines_rc=0
engines=$(awsro neptune describe-db-engine-versions --engine neptune --query 'DBEngineVersions[].EngineVersion' 2>&1) || engines_rc=$?
if ((engines_rc == 0)) && [[ -n ${engines//[[:space:]]/} && $engines != "None" ]]; then
  pass "neptune: engine versions available in ${REGION}: $(one_line "$engines")"
  info "neptune: choose neptune_engine_version from that list; public_endpoint needs 1.4.6.0 or later"
else
  fail "neptune: engine versions could not be listed: $(one_line "$engines")"
fi

for class in $NEPTUNE_CLASSES; do
  orderable_rc=0
  orderable=$(awsro neptune describe-orderable-db-instance-options --engine neptune --db-instance-class "$class" \
    --query 'OrderableDBInstanceOptions[].EngineVersion' 2>&1) || orderable_rc=$?
  if ((orderable_rc != 0)); then
    fail "neptune: orderable options for ${class} could not be read: $(one_line "$orderable")"
  elif [[ -z ${orderable//[[:space:]]/} || $orderable == "None" ]]; then
    if [[ $class == "db.t3.medium" ]]; then
      fail "neptune: ${class} (the stack default) is NOT orderable in ${REGION}"
    else
      info "neptune: ${class} is not orderable in ${REGION} (the default db.t3.medium is what matters)"
    fi
  else
    orderable_versions=$(printf '%s' "$orderable" | tr '\t' '\n' | sort -u | tr '\n' ' ')
    pass "neptune: ${class} is orderable in ${REGION} for engine versions: $(one_line "$orderable_versions")"
  fi
done

# ---------------------------------------------------------------- 5. SSM port-forwarding host

offering_rc=0
offering=$(awsro ec2 describe-instance-type-offerings --location-type availability-zone \
  --filters "Name=location,Values=${AZ}" "Name=instance-type,Values=${SSM_INSTANCE_TYPE}" \
  --query 'InstanceTypeOfferings[].InstanceType' 2>&1) || offering_rc=$?
if ((offering_rc == 0)) && [[ $offering == "$SSM_INSTANCE_TYPE" ]]; then
  pass "ssm host: ${SSM_INSTANCE_TYPE} is offered in ${AZ}"
else
  ssm_fail "ssm host: ${SSM_INSTANCE_TYPE} is not offered in ${AZ}, or not checked: $(one_line "$offering")"
fi

ami_rc=0
ami=$(awsro ssm get-parameter --name "$AMI_PARAMETER" --query 'Parameter.Value' 2>&1) || ami_rc=$?
if ((ami_rc == 0)) && [[ $ami =~ ^ami-[0-9a-f]+$ ]]; then
  pass "ssm host: public image parameter ${AMI_PARAMETER} resolves to ${ami}"
else
  ssm_fail "ssm host: public image parameter ${AMI_PARAMETER} not readable: $(one_line "$ami")"
fi
info "ssm host: that the image ships a working SSM agent is NOT checked here (documentation: 'likely' preinstalled)"

# ---------------------------------------------------------------- 6. missing list rates (optional)

if ((WITH_PRICING == 1)); then
  # The Price List Query API is served from us-east-1 whatever region is priced.
  price_rc=0
  price=$(aws --region us-east-1 --no-cli-pager --output text pricing get-products --service-code AmazonEC2 --max-items 1 \
    --filters "Type=TERM_MATCH,Field=regionCode,Value=${REGION}" "Type=TERM_MATCH,Field=instanceType,Value=${SSM_INSTANCE_TYPE}" \
    "Type=TERM_MATCH,Field=operatingSystem,Value=Linux" "Type=TERM_MATCH,Field=tenancy,Value=Shared" \
    "Type=TERM_MATCH,Field=preInstalledSw,Value=NA" "Type=TERM_MATCH,Field=capacitystatus,Value=Used" \
    --query 'PriceList[0]' 2>&1) || price_rc=$?
  if ((price_rc == 0)); then
    usd=$(printf '%s' "$price" | grep -o '"USD":"[0-9.]*"' | sort -u | tr '\n' ' ' || true)
    info "rates: EC2 ${SSM_INSTANCE_TYPE} Linux on-demand in ${REGION}, USD per hour (list price, estimate input only): ${usd:-not found in the reply}"
  else
    info "rates: EC2 ${SSM_INSTANCE_TYPE} rate not read (aws exit ${price_rc}): $(one_line "$price")"
  fi

  price_rc=0
  price=$(aws --region us-east-1 --no-cli-pager --output text pricing get-products --service-code AmazonEC2 --max-items 1 \
    --filters "Type=TERM_MATCH,Field=regionCode,Value=${REGION}" "Type=TERM_MATCH,Field=productFamily,Value=Storage" \
    "Type=TERM_MATCH,Field=volumeApiName,Value=gp3" \
    --query 'PriceList[0]' 2>&1) || price_rc=$?
  if ((price_rc == 0)); then
    usd=$(printf '%s' "$price" | grep -o '"USD":"[0-9.]*"' | sort -u | tr '\n' ' ' || true)
    info "rates: EBS gp3 storage in ${REGION}, USD per GB-month (list price, estimate input only): ${usd:-not found in the reply}"
  else
    info "rates: EBS gp3 rate not read (aws exit ${price_rc}): $(one_line "$price")"
  fi
else
  info "rates: EC2 ${SSM_INSTANCE_TYPE} and EBS gp3 list rates NOT read (--with-pricing is opt-in: the cost status of the Price List Query API is unconfirmed)"
fi

# ---------------------------------------------------------------- result

if ((FAILS == 0)); then
  printf 'RESULT  all checks passed (INFO lines are not checks)\n'
  exit 0
fi
printf 'RESULT  %s check(s) FAILED\n' "$FAILS"
exit 1
