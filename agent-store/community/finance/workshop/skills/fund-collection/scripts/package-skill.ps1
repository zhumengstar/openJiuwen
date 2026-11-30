# 打包 fund-collection Skill
# 用法:
#   .\scripts\package-skill.ps1
#   .\scripts\package-skill.ps1 -Profile Contract -Version 1.0.0

param(
    [ValidateSet("Full", "Contract")]
    [string]$Profile = "Full",
    [string]$Version = "1.0.0"
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
$OutDir = Join-Path $Root "dist"
$Suffix = if ($Profile -eq "Contract") { "contract" } else { "full" }
$ZipName = "fund-collection-skill-$Suffix-$Version.zip"
$ZipPath = Join-Path $OutDir $ZipName
$Stage = Join-Path $env:TEMP "fund-collection-pack-$Suffix"
$Dest = Join-Path $Stage "fund-collection"

function Copy-TreeFiltered {
    param(
        [string]$Source,
        [string]$Target,
        [string[]]$ExcludeNames = @()
    )
    if (-not (Test-Path $Source)) { return }
    New-Item -ItemType Directory -Path $Target -Force | Out-Null
    Get-ChildItem -Path $Source -Force | ForEach-Object {
        if ($ExcludeNames -contains $_.Name) { return }
        if ($_.PSIsContainer) {
            Copy-TreeFiltered -Source $_.FullName -Target (Join-Path $Target $_.Name) -ExcludeNames $ExcludeNames
        } else {
            Copy-Item $_.FullName (Join-Path $Target $_.Name) -Force
        }
    }
}

if (Test-Path $Stage) { Remove-Item -Recurse -Force $Stage }
New-Item -ItemType Directory -Path $Dest | Out-Null

$rootFiles = @(
    "SKILL.md",
    "README.md",
    "CHANGELOG.md",
    "metadata.json"
)
foreach ($f in $rootFiles) {
    $src = Join-Path $Root $f
    if (Test-Path $src) { Copy-Item $src (Join-Path $Dest $f) }
}

# 部署指导文档：两种 Profile 均含（宿主对接 + QA 自测入口）
New-Item -ItemType Directory -Path (Join-Path $Dest "docs") -Force | Out-Null
Copy-Item (Join-Path $Root "docs\资金归集Skill测试和部署指导文档.md") (Join-Path $Dest "docs\资金归集Skill测试和部署指导文档.md")

Copy-TreeFiltered -Source (Join-Path $Root "resources") -Target (Join-Path $Dest "resources") `
    -ExcludeNames @("__pycache__")
Copy-TreeFiltered -Source (Join-Path $Root "examples") -Target (Join-Path $Dest "examples") `
    -ExcludeNames @()

New-Item -ItemType Directory -Path (Join-Path $Dest "scripts") -Force | Out-Null
Copy-Item (Join-Path $Root "scripts\normalize_result.py") (Join-Path $Dest "scripts\normalize_result.py")
Copy-Item (Join-Path $Root "scripts\package-skill.ps1") (Join-Path $Dest "scripts\package-skill.ps1")

if ($Profile -eq "Full") {
    Copy-TreeFiltered -Source (Join-Path $Root "scripts\runtime") -Target (Join-Path $Dest "scripts\runtime") `
        -ExcludeNames @("__pycache__")
    Copy-TreeFiltered -Source (Join-Path $Root "tests") -Target (Join-Path $Dest "tests") `
        -ExcludeNames @("__pycache__", ".pytest_cache")
    Copy-TreeFiltered -Source (Join-Path $Root "docs") -Target (Join-Path $Dest "docs") `
        -ExcludeNames @()
}

if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Path $OutDir | Out-Null }
if (Test-Path $ZipPath) { Remove-Item -Force $ZipPath }

Compress-Archive -Path $Dest -DestinationPath $ZipPath -Force
Remove-Item -Recurse -Force $Stage

Write-Host "Profile: $Profile"
Write-Host "Created: $ZipPath"
if ($Profile -eq "Full") {
    Write-Host "Verify: python -m pytest tests/unit -q"
    Write-Host "CLI:    python tests/fund_collection_cli_test.py --script `"我要买10000元产品A产品;yes;yes;yes`""
} else {
    Write-Host "Install: unzip to skills/fund-collection/ then registerSkill"
}
