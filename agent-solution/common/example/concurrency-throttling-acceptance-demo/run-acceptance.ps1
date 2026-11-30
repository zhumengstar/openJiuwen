# DFX-002 并发限流验收：一键构建 SUT + 跑黑盒验收测试（Windows PowerShell）。
# 用法：.\run-acceptance.ps1 [-Groups smoke] [-ExcludedGroups pending]
param(
    [string]$Groups = "smoke",
    [string]$ExcludedGroups = "pending"
)
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

Write-Host "==> 1/2 构建 SUT fat jar（concurrency-agent-runtime）"
mvn -q -pl concurrency-agent-runtime -am package "-DskipTests"

Write-Host "==> 2/2 跑验收测试（groups=$Groups, excludedGroups=$ExcludedGroups）"
mvn -Pexample-acceptance -pl acceptance-tests -am test "-Dgroups=$Groups" "-DexcludedGroups=$ExcludedGroups"

Write-Host "==> 完成。"
