variable "region" {
  description = "AWS region. Singapore by default."
  type        = string
  default     = "ap-southeast-1"
}

variable "az" {
  description = "Availability zone within the region."
  type        = string
  default     = "ap-southeast-1a"
}

variable "instance_type" {
  description = "Storage-optimized shape with local NVMe instance store (not EBS-only, not burstable)."
  type        = string
  default     = "i4i.xlarge"
}

variable "subnet_cidr" {
  description = "CIDR for the benchmark subnet."
  type        = string
  default     = "172.31.0.0/24"
}

variable "ssh_cidr" {
  description = "Operator CIDR allowed to SSH to the host (set to your IP/32)."
  type        = string
}

variable "key_name" {
  description = "Name of the pre-provisioned EC2 key pair for SSH access."
  type        = string
}

variable "ssh_user" {
  description = "Login user for the chosen AMI (ubuntu for the default Canonical AMI)."
  type        = string
  default     = "ubuntu"
}

variable "root_volume_gb" {
  description = "Root EBS volume size in GiB (OS + artifact). DB data lives on the NVMe instance store."
  type        = number
  default     = 30
}

variable "tags" {
  description = "Extra tags applied to all resources."
  type        = map(string)
  default     = {}
}
