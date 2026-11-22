output "host_public_ip" {
  description = "Public IP for SSH and scp."
  value       = aws_instance.bench.public_ip
}

output "host_private_ip" {
  description = "Private IP of the benchmark host."
  value       = aws_instance.bench.private_ip
}

output "ssh_user" {
  description = "Login user for the AMI."
  value       = var.ssh_user
}

output "nvme_device" {
  description = "Expected local NVMe instance-store device (the Ansible play auto-detects, this is a hint)."
  value       = "/dev/nvme1n1"
}

output "ssh_command" {
  description = "Convenience SSH command."
  value       = "ssh ${var.ssh_user}@${aws_instance.bench.public_ip}"
}
