@echo off
chcp 65001 >nul
cd /d "%~dp0"
echo [1/3] 安装 Windows 离线打包依赖...
python -m pip install -r requirements.txt pyinstaller
echo [2/3] 生成免单文件解压的目录型绿色包 (供固态U盘直接运行，不在电脑C盘释放临时源码)...
pyinstaller --noconfirm --clean --windowed --onedir ^
  --name "启动申报助手" ^
  --add-data "schemas;schemas" ^
  --add-data "companies;companies" ^
  rczx_filler\cli.py
echo [3/3] 打包完成！输出目录：dist\启动申报助手\
pause
