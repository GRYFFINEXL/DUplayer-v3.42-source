@echo off
chcp 65001 >nul
cd /d "%~dp0"
echo.
echo   LUMEN 光影播放器 启动中...
echo.
node server.js
echo.
echo   服务已停止，按任意键关闭窗口。
pause >nul
