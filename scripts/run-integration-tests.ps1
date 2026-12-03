param(
    [string]$MavenCommand = 'mvn',
    [ValidateRange(1, 2)][int]$Runs = 2
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
if ($MavenCommand -eq 'mvn' -and -not (Get-Command mvn -ErrorAction SilentlyContinue)) {
    $cached = Get-ChildItem (Join-Path $env:USERPROFILE '.m2/wrapper/dists') -Filter mvn.cmd -Recurse |
        Sort-Object FullName -Descending | Select-Object -First 1
    if (-not $cached) { throw 'Maven is required: add mvn to PATH or pass -MavenCommand' }
    $MavenCommand = $cached.FullName
}

$repo = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$session = [DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss') + '-' + [guid]::NewGuid().ToString('N').Substring(0, 6)
$output = Join-Path $repo "services/target/integration-results/$session"
New-Item -ItemType Directory -Path $output -Force | Out-Null
$inputs = @(
    'services/pom.xml', 'services/card-management/pom.xml', 'services/authorization/pom.xml', 'services/switch/pom.xml',
    'services/card-management/src/test/java/com/processing/cardmanagement/repositories/CardRepositoryIT.java',
    'services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java',
    'services/switch/src/test/java/com/processing/integration/ProcessingChainIT.java',
    'scripts/run-integration-tests.ps1', '.github/workflows/practice-6-integration.yml'
)
$hashes = [ordered]@{}
foreach ($inputFile in $inputs) {
    $hashes[$inputFile] = (Get-FileHash -LiteralPath (Join-Path $repo $inputFile) -Algorithm SHA256).Hash.ToLowerInvariant()
}
$results = [Collections.Generic.List[object]]::new()
$succeeded = $false
Push-Location $repo
try {
    & docker info --format '{{.ServerVersion}}'
    if ($LASTEXITCODE -ne 0) { throw 'Docker is not running' }
    for ($run = 1; $run -le $Runs; $run++) {
        $name = "run-$run"
        & $MavenCommand -B -ntp -f services/pom.xml -Pintegration-tests verify "-Dintegration.reportSuffix=$session/$name" 2>&1 |
            Tee-Object -FilePath (Join-Path $output "$name.log")
        $exitCode = $LASTEXITCODE
        $summary = [ordered]@{ tests = 0; failures = 0; errors = 0; skipped = 0 }
        $classes = [Collections.Generic.List[string]]::new()
        foreach ($module in @('card-management', 'authorization', 'switch')) {
            $reports = Join-Path $repo "services/$module/target/failsafe-reports/$session/$name"
            foreach ($file in (Get-ChildItem -LiteralPath $reports -Filter 'TEST-*.xml' -ErrorAction SilentlyContinue)) {
                $suite = ([xml](Get-Content -LiteralPath $file.FullName -Raw)).testsuite
                $classes.Add([string]$suite.name)
                foreach ($key in @('tests', 'failures', 'errors', 'skipped')) { $summary[$key] += [int]$suite.$key }
            }
        }
        $results.Add(@{ name = $name; exitCode = $exitCode; result = $summary; classes = $classes.ToArray() })
        $expected = @('com.processing.cardmanagement.repositories.CardRepositoryIT',
            'com.processing.authorization.repositories.LimitUsageRepositoryIT', 'com.processing.integration.ProcessingChainIT')
        if ($exitCode -ne 0 -or $summary.tests -eq 0 -or $summary.failures -or $summary.errors -or $summary.skipped) {
            throw "Integration tests failed: $name (Maven exit $exitCode). See $output/$name.log"
        }
        if (Compare-Object ($expected | Sort-Object) ($classes | Sort-Object)) { throw "${name}: missing or unexpected IT class" }
    }
    foreach ($inputFile in $inputs) {
        $current = (Get-FileHash -LiteralPath (Join-Path $repo $inputFile) -Algorithm SHA256).Hash.ToLowerInvariant()
        if ($current -cne $hashes[$inputFile]) { throw "Input changed during verification: $inputFile" }
    }
    $succeeded = $true
} finally {
    @{ session = $session; completedAtUtc = [DateTime]::UtcNow.ToString('o'); success = $succeeded;
        runs = $results.ToArray(); sourceSha256 = $hashes } | ConvertTo-Json -Depth 7 |
        Set-Content -LiteralPath (Join-Path $output 'summary.json') -Encoding utf8
    Pop-Location
}
