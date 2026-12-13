# 오늘 뭐해 — 고가용성 구성
#
#   인터넷 → ALB(두 가용 영역) → EC2 a(AZ-1), EC2 b(AZ-2) → RDS PostgreSQL(Multi-AZ)
#
# - 서버 한 대(또는 가용 영역 하나)가 죽어도 ALB 헬스체크가 그 서버를 빼고 다른 서버로 보낸다
# - DB 를 서버 밖(RDS)으로 뺐다. 서버 안에 두면 그 서버가 죽을 때 DB 도 같이 죽어 두 대로 늘린 의미가 없다
# - 블루그린: 서버마다 blue(8081)·green(8082) 자리가 있고, 대상 그룹도 색마다 하나다.
#   리스너의 기본 동작이 가리키는 대상 그룹이 "지금 트래픽을 받는 색"이며, 배포 스크립트(deploy/bluegreen.sh)가 바꾼다

terraform {
  required_version = ">= 1.6"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 5.0"
    }
  }
}

provider "aws" {
  region = var.region
}

locals {
  name    = "oneulmwohae"
  azs     = slice(data.aws_availability_zones.available.names, 0, 2)
  servers = ["a", "b"]
  colors  = { blue = 8081, green = 8082 }
  # 대상 그룹 연결: 색 2개 × 서버 2대
  attachments = {
    for pair in setproduct(keys(local.colors), range(length(local.servers))) :
    "${pair[0]}-${local.servers[pair[1]]}" => { color = pair[0], index = pair[1] }
  }
  https = var.certificate_arn != ""
}

data "aws_availability_zones" "available" {
  state = "available"
}

# --- 네트워크: 가용 영역 2개에 공개 서브넷(ALB·서버)과 비공개 서브넷(DB) ---

resource "aws_vpc" "main" {
  cidr_block           = "10.20.0.0/16"
  enable_dns_hostnames = true
  tags                 = { Name = local.name }
}

resource "aws_internet_gateway" "main" {
  vpc_id = aws_vpc.main.id
}

# 서버도 공개 서브넷에 둔다. 비공개 서브넷 + NAT 게이트웨이가 더 닫힌 구성이지만 NAT 가 월 수십 달러라,
# 대신 보안 그룹으로 앱 포트는 ALB 에서만, SSH 는 관리자 IP 에서만 받는다
resource "aws_subnet" "public" {
  count                   = 2
  vpc_id                  = aws_vpc.main.id
  cidr_block              = cidrsubnet(aws_vpc.main.cidr_block, 8, count.index)
  availability_zone       = local.azs[count.index]
  map_public_ip_on_launch = true
  tags                    = { Name = "${local.name}-public-${count.index}" }
}

resource "aws_subnet" "private" {
  count             = 2
  vpc_id            = aws_vpc.main.id
  cidr_block        = cidrsubnet(aws_vpc.main.cidr_block, 8, 10 + count.index)
  availability_zone = local.azs[count.index]
  tags              = { Name = "${local.name}-private-${count.index}" }
}

resource "aws_route_table" "public" {
  vpc_id = aws_vpc.main.id
  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.main.id
  }
}

resource "aws_route_table_association" "public" {
  count          = 2
  subnet_id      = aws_subnet.public[count.index].id
  route_table_id = aws_route_table.public.id
}

# --- 보안 그룹 ---

resource "aws_security_group" "alb" {
  name   = "${local.name}-alb"
  vpc_id = aws_vpc.main.id
  ingress {
    from_port   = 80
    to_port     = 80
    protocol    = "tcp"
    cidr_blocks = ["0.0.0.0/0"]
  }
  ingress {
    from_port   = 443
    to_port     = 443
    protocol    = "tcp"
    cidr_blocks = ["0.0.0.0/0"]
  }
  egress {
    from_port   = 0
    to_port     = 0
    protocol    = "-1"
    cidr_blocks = ["0.0.0.0/0"]
  }
}

resource "aws_security_group" "app" {
  name   = "${local.name}-app"
  vpc_id = aws_vpc.main.id
  ingress {
    description     = "blue/green app ports, ALB only"
    from_port       = 8081
    to_port         = 8082
    protocol        = "tcp"
    security_groups = [aws_security_group.alb.id]
  }
  ingress {
    description = "SSH for deploy, admin only"
    from_port   = 22
    to_port     = 22
    protocol    = "tcp"
    cidr_blocks = [var.admin_cidr]
  }
  egress {
    from_port   = 0
    to_port     = 0
    protocol    = "-1"
    cidr_blocks = ["0.0.0.0/0"]
  }
}

resource "aws_security_group" "db" {
  name   = "${local.name}-db"
  vpc_id = aws_vpc.main.id
  ingress {
    from_port       = 5432
    to_port         = 5432
    protocol        = "tcp"
    security_groups = [aws_security_group.app.id]
  }
}

# --- 서버 2대: 가용 영역마다 한 대 ---

data "aws_ssm_parameter" "al2023_arm64" {
  name = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64"
}

resource "aws_key_pair" "deploy" {
  key_name   = "${local.name}-deploy"
  public_key = file(pathexpand(var.ssh_public_key_path))
}

resource "aws_instance" "app" {
  count                  = length(local.servers)
  ami                    = data.aws_ssm_parameter.al2023_arm64.value
  instance_type          = var.instance_type
  subnet_id              = aws_subnet.public[count.index].id
  vpc_security_group_ids = [aws_security_group.app.id]
  key_name               = aws_key_pair.deploy.key_name
  user_data              = file("${path.module}/user_data.sh")
  root_block_device {
    volume_size = 20
    volume_type = "gp3"
  }
  metadata_options {
    http_tokens = "required"
  }
  tags = { Name = "${local.name}-${local.servers[count.index]}" }
}

# --- ALB 와 색별 대상 그룹 ---

resource "aws_lb" "main" {
  name               = local.name
  load_balancer_type = "application"
  subnets            = aws_subnet.public[*].id
  security_groups    = [aws_security_group.alb.id]
}

resource "aws_lb_target_group" "app" {
  for_each = local.colors
  name     = "${local.name}-${each.key}"
  port     = each.value
  protocol = "HTTP"
  vpc_id   = aws_vpc.main.id
  # 전환 뒤 옛 색으로 가던 요청이 끝나길 기다리는 시간. bluegreen.sh 의 DRAIN_SECONDS 가 이보다 길다
  deregistration_delay = 30
  health_check {
    path                = "/actuator/health"
    matcher             = "200"
    interval            = 5
    timeout             = 3
    healthy_threshold   = 2
    unhealthy_threshold = 2 # 서버가 죽으면 약 10초(5초 × 2) 뒤 그 서버로 보내지 않는다
  }
}

resource "aws_lb_target_group_attachment" "app" {
  for_each         = local.attachments
  target_group_arn = aws_lb_target_group.app[each.value.color].arn
  target_id        = aws_instance.app[each.value.index].id
  port             = local.colors[each.value.color]
}

# 트래픽을 받는 리스너. HTTPS 인증서가 있으면 443, 없으면 80
resource "aws_lb_listener" "traffic" {
  load_balancer_arn = aws_lb.main.arn
  port              = local.https ? 443 : 80
  protocol          = local.https ? "HTTPS" : "HTTP"
  certificate_arn   = local.https ? var.certificate_arn : null
  ssl_policy        = local.https ? "ELBSecurityPolicy-TLS13-1-2-2021-06" : null
  default_action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.app["blue"].arn
  }
  # 어느 색으로 보낼지는 배포 스크립트가 바꾼다. terraform apply 가 되돌리지 않게 한다
  lifecycle {
    ignore_changes = [default_action]
  }
}

resource "aws_lb_listener" "http_redirect" {
  count             = local.https ? 1 : 0
  load_balancer_arn = aws_lb.main.arn
  port              = 80
  protocol          = "HTTP"
  default_action {
    type = "redirect"
    redirect {
      port        = "443"
      protocol    = "HTTPS"
      status_code = "HTTP_301"
    }
  }
}

# 상태 확인 주소는 밖에 열지 않는다 (ALB 헬스체크는 리스너를 거치지 않고 서버로 바로 간다)
resource "aws_lb_listener_rule" "hide_actuator" {
  listener_arn = aws_lb_listener.traffic.arn
  priority     = 1
  condition {
    path_pattern {
      values = ["/actuator/*"]
    }
  }
  action {
    type = "fixed-response"
    fixed_response {
      content_type = "text/plain"
      status_code  = "404"
    }
  }
}

# 관리자 IP 에서 X-Oneul-Color 헤더를 붙이면 그 색으로 보낸다.
# 1) 전환 전에 새 색만 골라 시험할 수 있다  2) ALB 는 리스너에 연결된 대상 그룹만 헬스체크하므로,
#    트래픽을 안 받는 색도 여기 걸어 둬야 "새 색이 건강한지"를 전환 전에 알 수 있다
resource "aws_lb_listener_rule" "pick_color" {
  for_each     = local.colors
  listener_arn = aws_lb_listener.traffic.arn
  priority     = each.key == "blue" ? 10 : 11
  condition {
    http_header {
      http_header_name = "X-Oneul-Color"
      values           = [each.key]
    }
  }
  condition {
    source_ip {
      values = [var.admin_cidr]
    }
  }
  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.app[each.key].arn
  }
}

# --- DB: RDS PostgreSQL (PostGIS 확장 사용 가능), 비공개 서브넷, 기본 Multi-AZ ---

resource "aws_db_subnet_group" "main" {
  name       = local.name
  subnet_ids = aws_subnet.private[*].id
}

resource "aws_db_instance" "main" {
  identifier                 = local.name
  engine                     = "postgres"
  engine_version             = "17"
  instance_class             = var.db_instance_class
  allocated_storage          = 20
  storage_type               = "gp3"
  storage_encrypted          = true
  db_name                    = "oneulmwohae"
  username                   = "oneulmwohae"
  password                   = var.db_password
  db_subnet_group_name       = aws_db_subnet_group.main.name
  vpc_security_group_ids     = [aws_security_group.db.id]
  publicly_accessible        = false
  multi_az                   = var.db_multi_az # 주 DB 가 죽으면 다른 가용 영역의 대기 DB 로 자동 전환(보통 1~2분)
  backup_retention_period    = 7
  auto_minor_version_upgrade = true
  deletion_protection        = true
  skip_final_snapshot        = false
  final_snapshot_identifier  = "${local.name}-final"
}
