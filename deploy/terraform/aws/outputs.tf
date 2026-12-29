output "instance_id" {
  description = "ID of the EC2 host."
  value       = aws_instance.host.id
}

output "public_ip" {
  description = "Elastic IP of the host. Point the domain_name A record here, if you set domain_name."
  value       = aws_eip.host.public_ip
}

output "domain_name" {
  description = "DNS name the production stack is meant to serve."
  value       = local.site_name
}

output "url" {
  description = "Address of the console once the stack is installed."
  value       = "https://${local.site_name}"
}

output "backup_bucket" {
  description = "S3 bucket for backups."
  value       = aws_s3_bucket.backups.bucket
}

output "backup_prefix" {
  description = "Key prefix the host may write under."
  value       = local.backup_prefix
}

output "anchor_bucket" {
  description = "S3 bucket (Object Lock) for audit-chain anchors."
  value       = aws_s3_bucket.anchors.bucket
}

output "ssm_session_command" {
  description = "Command that opens a shell on the host."
  value       = "aws ssm start-session --region ${var.region} --target ${aws_instance.host.id}"
}
