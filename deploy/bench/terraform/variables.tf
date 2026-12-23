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
  # The release tier (500M records) holds its whole key set in the off-heap
  # index: ~45 B/entry data + bucket table sized to 2x records, so ~35-40 GB of
  # RAM for 500M keys. The host must fit that plus page cache, matching the
  # original HaloDB 128 GB box. i4i.4xlarge gives 128 GB RAM and a single
  # 3.75 TB NVMe drive (no RAID needed by the auto-detect provisioning). Smaller
  # tiers (smoke/small/medium) can downsize to i4i.xlarge to cut cost.
  description = "Storage-optimized shape with local NVMe instance store (not EBS-only, not burstable). Release tier needs ~128 GB RAM for the 500M-key index (HaloDB parity); i4i.4xlarge is the single-drive match."
  type        = string
  default     = "i4i.4xlarge"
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
