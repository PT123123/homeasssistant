@echo off
REM 开机/手动启动本机 Home Assistant（WSL2 内，配置在 workspace/ha_config）
REM 用户名/密码/token 见 ha_config\.local_secret（勿外传）
start "" /min wsl -d Ubuntu-24.04 -u root -- bash -c "exec /root/ha-venv/bin/hass -c /mnt/c/Users/user/Desktop/homeasssistant/ha_config"
