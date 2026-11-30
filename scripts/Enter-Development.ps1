param(
    [string] $ToolsPath = (Join-Path $PSScriptRoot '..\..\.dev-tools')
)

# Activate the portable runtimes in the current PowerShell session.
$checkout = Split-Path -Parent $PSScriptRoot
$tools = (Resolve-Path -LiteralPath $ToolsPath -ErrorAction Stop).ProviderPath
$javaHome = Join-Path $tools 'jdk-25.0.5.1+2'
$javaBin = Join-Path $javaHome 'bin'
$nodeHome = Join-Path $tools 'node-v24.22.3-win-x64'

foreach ($requiredPath in @(
    (Join-Path $javaBin 'java.exe')
    (Join-Path $nodeHome 'node.exe')
)) {
    if (-not (Test-Path -LiteralPath $requiredPath -PathType Leaf)) {
        throw "Missing development workspace component: $requiredPath"
    }
}

Set-Location -LiteralPath $checkout -ErrorAction Stop
$otherPaths = $env:Path -split ';' | Where-Object { $_ -and $_ -notin @($javaBin, $nodeHome) }
$env:JAVA_HOME = $javaHome
$env:Path = (@($javaBin, $nodeHome) + $otherPaths) -join ';'
