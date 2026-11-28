output "bucket_name" {
  description = "Work bucket (export as SCHOLARCHAIN_P6_BUCKET for the scripts)."
  value       = aws_s3_bucket.work.bucket
}

output "application_id" {
  description = "EMR Serverless application id (export as SCHOLARCHAIN_P6_APPLICATION_ID)."
  value       = aws_emrserverless_application.spark.id
}

output "runtime_role_arn" {
  description = "Job runtime role ARN (export as SCHOLARCHAIN_P6_RUNTIME_ROLE_ARN)."
  value       = aws_iam_role.runtime.arn
}
