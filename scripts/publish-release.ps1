#Requires -Version 7.0
<#
.SYNOPSIS
  一键通过 GitHub 推送 App 更新：更新 build.cfg -> 提交 -> 打 tag vX.Y.Z -> 推送触发 GitHub Actions 自动签名构建与发布 Release。
.EXAMPLE
  pwsh -File scripts/publish-release.ps1 -VersionName 1.0.2 -VersionCode 3 -Notes "优化亮度拖动响应"
#>
param(
    [Parameter(Mandatory = $true)]
    [string]$VersionName,
    [Parameter(Mandatory = $true)]
    [int]$VersionCode,
    [string]$Notes = '功能优化与稳定性改进',
    [switch]$LocalBuildVerify
)

$ErrorActionPreference = 'Stop'
$proj = Split-Path $PSScriptRoot -Parent
Push-Location $proj
try {
    $cleanVer = $VersionName.Trim().TrimStart('v', 'V')
    $tag = "v$cleanVer"
    $cfgPath = Join-Path $proj 'build.cfg'

    # 先同步远端（如 Actions 自动更新的 update.json），避免 push 冲突
    git pull --rebase --autostash origin main
    if ($LASTEXITCODE -ne 0) { throw 'git pull --rebase origin main 失败' }

    $content = Get-Content $cfgPath -Raw -Encoding UTF8
    $content = [regex]::Replace($content, '(?m)^version_name=.*$', "version_name=$cleanVer")
    $content = [regex]::Replace($content, '(?m)^version_code=.*$', "version_code=$VersionCode")
    Set-Content $cfgPath -Value $content -Encoding UTF8 -NoNewline

    if ($LocalBuildVerify) {
        Write-Host "== Running local build verification for $tag =="
        & pwsh -NoLogo -NoProfile -File (Join-Path $proj 'build.ps1')
        if ($LASTEXITCODE -ne 0) { throw '本地构建验证失败，已中止发布' }
    }

    git add build.cfg
    git diff --cached --quiet
    if ($LASTEXITCODE -ne 0) {
        git commit -m "release: $tag ($Notes)"
        if ($LASTEXITCODE -ne 0) { throw 'git commit 失败' }
    }
    git tag -a $tag -m $Notes
    if ($LASTEXITCODE -ne 0) { throw "git tag $tag 失败" }
    git push origin main
    if ($LASTEXITCODE -ne 0) { throw 'git push origin main 失败' }
    git push origin $tag
    if ($LASTEXITCODE -ne 0) { throw "git push origin $tag 失败" }

    Write-Host ""
    Write-Host "已推送 $tag 到 GitHub！GitHub Actions 将自动编译、签名、发布 Release 并同步 update.json。"
    Write-Host "查看进度：https://github.com/3206136467a/mijia-ble-bulb/actions"
    Write-Host "发布页面：https://github.com/3206136467a/mijia-ble-bulb/releases/tag/$tag"
} finally {
    Pop-Location
}
