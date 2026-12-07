param(
    [Parameter(Mandatory)]
    [string] $PikoExe,
    [switch] $Unregister
)

$ErrorActionPreference = 'Stop'
$exe = (Resolve-Path -LiteralPath $PikoExe).ProviderPath
if ([IO.Path]::GetFileName($exe) -ine 'Piko.exe' -or !(Test-Path -LiteralPath $exe -PathType Leaf)) {
    throw '请选择新版 Piko 的 Piko.exe。'
}
$command = '"' + $exe + '" "%1"'
$root = 'HKCU:\Software\Classes\piko-share'
$commandKey = "$root\shell\open\command"
$current = if (Test-Path -LiteralPath $commandKey) { (Get-Item -LiteralPath $commandKey).GetValue('') }
if ($Unregister) {
    if ($current -ne $command) { throw '当前关联不指向这份 Piko。' }
    Remove-Item -LiteralPath $root -Recurse
    return
}
if ((Test-Path -LiteralPath $root) -and $current -ne $command) {
    throw 'piko-share 已被登记。请先撤销原关联。'
}
New-Item -Path $commandKey -Force | Out-Null
Set-Item -LiteralPath $root -Value 'URL:Piko Share'
New-ItemProperty -LiteralPath $root -Name 'URL Protocol' -Value '' -PropertyType String -Force | Out-Null
Set-Item -LiteralPath $commandKey -Value $command
