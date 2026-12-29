#!/bin/zsh
cd "$(dirname "$0")"
if [ ! -x ".venv/bin/python" ]; then
  echo "正在初始化本地 Python 虚拟环境..."
  python3 -m venv .venv
  .venv/bin/pip install -r requirements.txt
fi
echo "正在启动 RCZX2025 离线申报智能助手（Mac 可视化测试版）..."
exec .venv/bin/python -m rczx_filler.cli gui
