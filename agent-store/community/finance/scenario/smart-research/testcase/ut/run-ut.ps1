<#
run-ut.ps1 — smart-research 单元测试一键运行（Windows / PowerShell 5+）

用法：
  .\run-ut.ps1                              # Java + 前端 全量
  .\run-ut.ps1 -Target java                 # 仅 Java（等价根目录 mvn test）
  .\run-ut.ps1 -Module agents/lead-agent    # 仅单个 Java 模块
  .\run-ut.ps1 -Target frontend             # 仅前端（admin + user 的全部 test:* 脚本）
#>
[CmdletBinding()]
param(
    [ValidateSet('all', 'java', 'frontend')] [string]$Target = 'all',
    [string]$Module = ''
)

$ErrorActionPreference = 'Stop'
$Root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
Set-Location $Root
Write-Host "smart-research 根：$Root"

function Invoke-Java {
    $mvn = if (Get-Command mvn.cmd -ErrorAction SilentlyContinue) { 'mvn.cmd' } else { 'mvn' }
    if ($Module) { $mvnArgs = @('-pl', $Module, '-am', 'test') } else { $mvnArgs = @('test') }
    Write-Host "`n>> $mvn $($mvnArgs -join ' ')" -ForegroundColor Cyan
    & $mvn @mvnArgs
}

function Invoke-Frontend {
    foreach ($pkg in @('dryrun/admin', 'dryrun/user')) {
        $dir = Join-Path $Root $pkg
        if (-not (Test-Path $dir)) { continue }

        $pkgJson = Get-Content (Join-Path $dir 'package.json') -Raw | ConvertFrom-Json
        $scripts = @($pkgJson.scripts.PSObject.Properties |
            Where-Object { $_.Name -like 'test:*' } |
            Select-Object -ExpandProperty Name)
        if ($scripts.Count -eq 0) { continue }

        Push-Location $dir
        try {
            if (-not (Test-Path 'node_modules')) {
                Write-Host "`n>> ($pkg 缺少 node_modules) npm install" -ForegroundColor Yellow
                npm install
            }
            foreach ($s in $scripts) {
                Write-Host "`n>> $pkg :: npm run $s" -ForegroundColor Cyan
                npm run $s
            }
        }
        finally { Pop-Location }
    }
}

if ($Target -in @('all', 'java'))     { Invoke-Java }
if ($Target -in @('all', 'frontend')) { Invoke-Frontend }

Write-Host "`n完成。" -ForegroundColor Green
