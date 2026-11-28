# Var-file for scripts/plan.sh (no secrets, no account id).
# expected_account_id is NOT set here: scripts/plan.sh passes it with
# -var expected_account_id="$SCHOLARCHAIN_EXPECTED_ACCOUNT_ID" so there is one source.
environment   = "p6-emr-validation"
region        = "us-east-2"
release_label = "emr-spark-8.1.0"
