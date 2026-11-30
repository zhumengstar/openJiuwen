$ErrorActionPreference = "SilentlyContinue"

Write-Host "== Environment Check: post-loan-risk-eval-agent ==" -ForegroundColor Cyan

function Find-CommandPath {
    param(
        [string[]]$Names
    )

    foreach ($name in $Names) {
        $cmd = Get-Command $name -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($cmd) {
            return $cmd.Source
        }
    }
    return $null
}

function Test-CommandRun {
    param(
        [string]$Path,
        [string[]]$Arguments
    )

    $output = & $Path @Arguments 2>&1
    $ok = ($LASTEXITCODE -eq 0)
    return @{
        Ok = $ok
        Output = ($output | Out-String).Trim()
    }
}

function Find-PythonInstallation {
    $commonPaths = @(
        "$env:LOCALAPPDATA\Programs\Python\Python311\python.exe",
        "$env:LOCALAPPDATA\Programs\Python\Python310\python.exe",
        "$env:LOCALAPPDATA\Programs\Python\Python39\python.exe",
        "$env:USERPROFILE\AppData\Local\Programs\Python\Python311\python.exe",
        "$env:USERPROFILE\AppData\Local\Programs\Python\Python310\python.exe",
        "$env:USERPROFILE\AppData\Local\Programs\Python\Python39\python.exe",
        "C:\Program Files\Python311\python.exe",
        "C:\Program Files\Python310\python.exe",
        "C:\Program Files\Python39\python.exe"
    )
    foreach ($p in $commonPaths) {
        if (Test-Path $p) {
            return $p
        }
    }
    return $null
}

$pythonPath = Find-CommandPath -Names @("python", "py")
$pythonInstalledPath = Find-PythonInstallation

if ($pythonPath) {
    $pythonTest = Test-CommandRun -Path $pythonPath -Arguments @("--version")
    if ($pythonTest.Ok) {
        Write-Host "[OK] Python command available: $pythonPath" -ForegroundColor Green
        if ($pythonTest.Output) {
            Write-Host "     $($pythonTest.Output)"
        }
    } else {
        Write-Host "[WARN] Python alias found but not runnable: $pythonPath" -ForegroundColor Yellow
        if ($pythonInstalledPath) {
            Write-Host "       Found a real Python installation at: $pythonInstalledPath" -ForegroundColor Yellow
            Write-Host "       Add its directory to your PATH, or run it directly in the terminal." -ForegroundColor Yellow
        } else {
            Write-Host "       Install a real Python 3.9+ runtime and make sure python or py works in terminal." -ForegroundColor Yellow
            Write-Host "       Windows suggestion: winget install Python.Python.3.11" -ForegroundColor Yellow
        }
    }
} elseif ($pythonInstalledPath) {
    $pythonTest = Test-CommandRun -Path $pythonInstalledPath -Arguments @("--version")
    if ($pythonTest.Ok) {
        Write-Host "[OK] Python installed at: $pythonInstalledPath" -ForegroundColor Green
        if ($pythonTest.Output) {
            Write-Host "     $($pythonTest.Output)"
        }
        Write-Host "     Python is installed but not in your current PATH." -ForegroundColor Yellow
        Write-Host "     Add its directory to PATH, or run it directly: & '$pythonInstalledPath' dryrun\run_demo.py" -ForegroundColor Yellow
    } else {
        Write-Host "[WARN] Python found at $pythonInstalledPath but could not run it." -ForegroundColor Yellow
    }
} else {
    Write-Host "[WARN] No working python/py command found." -ForegroundColor Yellow
    Write-Host "       Install Python 3.9+ and make sure python or py works in terminal." -ForegroundColor Yellow
    Write-Host "       Windows suggestion: winget install Python.Python.3.11" -ForegroundColor Yellow
}

$gitPath = Find-CommandPath -Names @("git")
if ($gitPath) {
    $gitTest = Test-CommandRun -Path $gitPath -Arguments @("--version")
    if ($gitTest.Ok) {
        Write-Host "[OK] Git command available: $gitPath" -ForegroundColor Green
        if ($gitTest.Output) {
            Write-Host "     $($gitTest.Output)"
        }
    } else {
        Write-Host "[WARN] Git alias found but not runnable: $gitPath" -ForegroundColor Yellow
    }
    $repoRoot = & git rev-parse --show-toplevel 2>$null
    if ($LASTEXITCODE -eq 0 -and $repoRoot) {
        Write-Host "[OK] Current directory is inside a Git worktree: $repoRoot" -ForegroundColor Green
    } else {
        Write-Host "[WARN] Current directory is not inside a Git worktree." -ForegroundColor Yellow
        Write-Host "       If this folder came from a zip extraction, git status / git diff will not work."
        Write-Host "       Use git clone, or run git init here and then add a remote."
    }
} else {
    Write-Host "[WARN] No Git command found." -ForegroundColor Yellow
    Write-Host "       Install Git for Windows first."
}

Write-Host ""
Write-Host "Suggested next steps:" -ForegroundColor Cyan
Write-Host "1. Run: python dryrun/run_demo.py"
Write-Host "2. For change audit, make sure this folder contains .git or comes from git clone"
