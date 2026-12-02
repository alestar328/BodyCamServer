@echo off
rem Compila AeriaDescarga.exe con el csc de .NET Framework 4, que ya trae Windows.
rem No hace falta instalar nada. Deja el .exe en esta misma carpeta.
setlocal
set CSC=%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\csc.exe
if not exist "%CSC%" set CSC=%WINDIR%\Microsoft.NET\Framework\v4.0.30319\csc.exe
cd /d "%~dp0"
"%CSC%" /nologo /target:winexe /optimize+ /out:AeriaDescarga.exe ^
  /r:System.Windows.Forms.dll /r:System.Drawing.dll /r:System.Web.Extensions.dll ^
  /r:Microsoft.CSharp.dll /r:System.Core.dll ^
  AeriaDescarga.cs
exit /b %ERRORLEVEL%
