variable "region" {
  type    = string
  default = "ap-northeast-2" # 서울
}

variable "admin_cidr" {
  description = "SSH 와 색 고르기 헤더를 허용할 관리자 IP (예: 203.0.113.7/32)"
  type        = string
}

variable "ssh_public_key_path" {
  description = "배포용 SSH 공개 키. bluegreen.sh 는 같은 쌍의 개인 키(SSH_KEY)로 접속한다"
  type        = string
  default     = "~/.ssh/oneulmwohae.pub"
}

variable "instance_type" {
  description = "서버 크기. 블루그린 전환 중에는 한 서버에 앱이 두 개(옛 색·새 색) 떠서 메모리 2GB 이상 권장"
  type        = string
  default     = "t4g.small"
}

variable "db_instance_class" {
  type    = string
  default = "db.t4g.micro"
}

variable "db_multi_az" {
  description = "DB 를 두 가용 영역에 둔다(대기 DB). 끄면 비용이 절반이지만 DB 가 단일 장애점이 된다"
  type        = bool
  default     = true
}

variable "db_password" {
  type      = string
  sensitive = true
}

variable "certificate_arn" {
  description = "ACM 인증서 ARN(도메인 필요). 비우면 HTTP 80 만 연다"
  type        = string
  default     = ""
}
