param(
    [Parameter(Mandatory)]
    [string] $Tasks
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false

$taskNames = @($Tasks.Trim() -split '\s+')
if ($taskNames.Where({ $_ -cnotmatch '^mxc-[a-z][a-z0-9-]*$' }).Count -or
    @($taskNames | Select-Object -Unique).Count -ne $taskNames.Count -or
    $taskNames.Where({ $_ -in 'mxc-ci', 'mxc-review', 'mxc-release-acceptance' }).Count) {
    throw 'Expected a unique list of MXC product task IDs.'
}
if ($taskNames.Count -gt 1 -and ($taskNames -contains 'mxc-foundation' -or $taskNames -contains 'mxc-schema')) {
    throw 'MXC foundation and schema each run in a standalone job.'
}

$workspace = (Get-Location).Path
$architecture = [System.Runtime.InteropServices.RuntimeInformation]::OSArchitecture
if ($IsWindows -and $architecture -eq 'X64') {
    $runtime = 'windows-x86_64'
    $library = 'mxc_ffi.dll'
    $python = 'python'
    $maven = Join-Path $workspace 'mvnw.cmd'
    if ($taskNames[0] -ne 'mxc-foundation') {
        if ($env:VSCMD_ARG_TGT_ARCH -notin 'amd64', 'x64') {
            $vswhere = "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe"
            $visualStudio = & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
            if ($LASTEXITCODE -ne 0 -or !$visualStudio) { throw 'The runner lacks the Visual C++ x64 toolset.' }
            & (Join-Path $visualStudio 'Common7\Tools\Launch-VsDevShell.ps1') -Arch amd64 -HostArch amd64 -SkipAutomaticLocation
        }
        Get-Command cl.exe, link.exe, dumpbin.exe | Out-Null
    }
} elseif (($IsLinux -and $architecture -eq 'X64') -or ($IsMacOS -and $architecture -eq 'Arm64')) {
    $runtime = if ($IsLinux) { 'linux-x86_64' } else { 'macos-aarch64' }
    $library = if ($IsLinux) { 'libmxc_ffi.so' } else { 'libmxc_ffi.dylib' }
    $python = 'python3'
    $maven = Join-Path $workspace 'mvnw'
} else {
    throw "No MXC product tasks are configured for the current host architecture $architecture."
}

function Initialize-Maven {
    $properties = Get-Content -LiteralPath (Join-Path $workspace '.mvn/wrapper/maven-wrapper.properties')
    $checksums = @($properties | Where-Object { $_ -match '^distributionSha256Sum=' })
    if ($checksums.Count -ne 1 -or $checksums[0] -notmatch '^distributionSha256Sum=[a-fA-F0-9]{64}$') {
        throw 'Maven Wrapper must pin the distribution SHA-256 before downloading Maven.'
    }
    $verboseSetting = $env:MVNW_VERBOSE
    try {
        $env:MVNW_VERBOSE = 'true'
        for ($attempt = 1; $attempt -le 3; $attempt++) {
            & $maven --version
            if ($LASTEXITCODE -eq 0) { return }
            if ($attempt -lt 3) {
                Write-Warning "Maven Wrapper attempt $attempt failed. Retrying the pinned distribution."
                Start-Sleep -Seconds $attempt
            }
        }
        throw 'Maven Wrapper failed to start after three attempts.'
    } finally {
        $env:MVNW_VERBOSE = $verboseSetting
    }
}

$runtimeSet = $runtime.Split('-')[0]
$runRoot = Join-Path $env:RUNNER_TEMP ("mxc-tasks-" + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $runRoot | Out-Null
$candidateVariables = @('MXC_CANDIDATE_JAR', 'MXC_CANDIDATE_POM', 'MXC_CANDIDATE_VERSION', 'MXC_CANDIDATE_SHA256')
foreach ($key in $candidateVariables) {
    Remove-Item -LiteralPath "Env:$key" -ErrorAction SilentlyContinue
}

Initialize-Maven
$needsCandidate = $taskNames.Where({ $_ -notin 'mxc-foundation', 'mxc-schema', 'mxc-native-build', 'mxc-abi-generator' }).Count -gt 0
if ($taskNames[0] -ne 'mxc-foundation') {
    $profile = if ($taskNames.Count -eq 1 -and $taskNames[0] -in 'mxc-schema', 'mxc-native-build') {
        $taskNames[0]
    } else {
        'mxc-abi-generator'
    }
    $environmentFile = Join-Path $runRoot 'environment.json'
    $prepareOptions = @('--check', $profile, '--environment-file', $environmentFile)
    if ($IsLinux) { $prepareOptions += '--install-system' }
    & $python eng/build/prepare.py @prepareOptions
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    $prepared = Get-Content -LiteralPath $environmentFile -Raw | ConvertFrom-Json -AsHashtable
    foreach ($entry in $prepared.GetEnumerator()) {
        [Environment]::SetEnvironmentVariable($entry.Key, $entry.Value, 'Process')
    }
}

$hosted = $IsLinux -and $env:RUNNER_ENVIRONMENT -eq 'github-hosted'
$separateConsumers = !$IsLinux -and $taskNames -contains 'mxc-consumers'
$results = [System.Collections.Concurrent.ConcurrentDictionary[string, int]]::new()

function Invoke-Batch([string[]] $Names, [int] $Workers = 1, [switch] $Assemble) {
    $steps = @()
    if ($Assemble) {
        $steps += @{ Name = 'assembly'; Arguments = @('eng/package/build.py', '--runtime-set', $runtimeSet) }
    }
    foreach ($name in $Names) {
        $arguments = @('eng/build/check_task.py', $name)
        if ($hosted) { $arguments += '--hosted' }
        if ($name -eq 'mxc-packaging' -and $separateConsumers) { $arguments += '--separate-consumers' }
        $steps += @{ Name = $name; Arguments = $arguments }
    }
    $steps | ForEach-Object -ThrottleLimit $Workers -Parallel {
        $PSNativeCommandUseErrorActionPreference = $false
        Set-Location -LiteralPath $using:workspace
        $program = $using:python
        $statuses = $using:results
        $step = $_
        $arguments = $step.Arguments
        Write-Host "Running $($step.Name)"
        # Forward native stderr as text before the parent runspace can terminate on its first line.
        & $program @arguments 2>&1 | ForEach-Object { [string]$_ }
        $statuses[$step.Name] = $LASTEXITCODE
    }
    foreach ($step in $steps) {
        if (!$results.ContainsKey($step.Name)) { throw "No process status for $($step.Name)." }
        if ($results[$step.Name] -ne 0) { Write-Warning "$($step.Name) exited $($results[$step.Name])." }
    }
}

function Set-NativeLibrary {
    $pins = Get-Content -LiteralPath (Join-Path $workspace 'eng/native/pins.json') -Raw | ConvertFrom-Json -AsHashtable
    $target = $pins.targets[$runtime]
    $targetDirectory = if ($env:MXC_NATIVE_TARGET_DIR) { $env:MXC_NATIVE_TARGET_DIR } else { "target/native-build/$runtime" }
    $path = Join-Path $targetDirectory "$target/release/$library"
    if (Test-Path -LiteralPath $path -PathType Leaf) {
        $env:MXC_NATIVE_LIBRARY = (Resolve-Path -LiteralPath $path).Path
    }
}

$remaining = $taskNames
$nativeProduced = $taskNames -contains 'mxc-native-build'
if ($nativeProduced) {
    if ($env:MXC_NATIVE_ROOT) {
        $env:MXC_NATIVE_OUTPUT_ROOT = $env:MXC_NATIVE_ROOT
    } elseif ($env:MXC_NATIVE_OUTPUT_ROOT) {
        $env:MXC_NATIVE_ROOT = $env:MXC_NATIVE_OUTPUT_ROOT
    }
    Invoke-Batch @('mxc-native-build')
    if ($results['mxc-native-build'] -ne 0) { exit $results['mxc-native-build'] }
    $remaining = $remaining.Where({ $_ -ne 'mxc-native-build' })
    if ($remaining -contains 'mxc-abi-generator') { Set-NativeLibrary }
}

$frozen = @{}
if ($needsCandidate) {
    $abiBesideAssembly = $nativeProduced -and ($remaining -contains 'mxc-abi-generator') -and $env:MXC_NATIVE_LIBRARY
    if ($abiBesideAssembly) {
        Invoke-Batch @('mxc-abi-generator') -Assemble -Workers 2
        $remaining = $remaining.Where({ $_ -ne 'mxc-abi-generator' })
    } else {
        Invoke-Batch -Assemble
    }
    if ($results['assembly'] -eq 0) {
        $product = Join-Path $workspace 'modules/mxc'
        $model = [xml](Get-Content -LiteralPath (Join-Path $product 'pom.xml') -Raw)
        $version = [string]$model.project.version
        if ($version -cnotmatch '^[A-Za-z0-9][A-Za-z0-9.+-]*$') { throw 'Unexpected Maven candidate version.' }
        $candidate = Join-Path $runRoot 'candidate'
        New-Item -ItemType Directory -Path $candidate | Out-Null
        $baseName = "mxc-$version"
        Copy-Item -LiteralPath (Join-Path $product 'pom.xml') -Destination (Join-Path $candidate "$baseName.pom")
        foreach ($suffix in '.jar', '-sources.jar', '-javadoc.jar') {
            Copy-Item -LiteralPath (Join-Path $product "target/$baseName$suffix") -Destination $candidate
        }
        foreach ($file in Get-ChildItem -LiteralPath $candidate -File) {
            $frozen[$file.FullName] = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
        }
        $env:MXC_CANDIDATE_JAR = Join-Path $candidate "$baseName.jar"
        $env:MXC_CANDIDATE_POM = Join-Path $candidate "$baseName.pom"
        $env:MXC_CANDIDATE_VERSION = $version
        $env:MXC_CANDIDATE_SHA256 = $frozen[$env:MXC_CANDIDATE_JAR]
        Write-Host "MXC package candidate $version, SHA-256 $env:MXC_CANDIDATE_SHA256"
        if ($remaining -contains 'mxc-abi-generator') { Set-NativeLibrary }
    } else {
        foreach ($name in $remaining.Where({ $_ -ne 'mxc-abi-generator' })) {
            Write-Warning "BLOCKED $name because no verified MXC candidate was assembled."
        }
        $remaining = $remaining.Where({ $_ -eq 'mxc-abi-generator' })
    }
}

function Assert-FrozenCandidate {
    foreach ($path in $frozen.Keys) {
        if (!(Test-Path -LiteralPath $path -PathType Leaf) -or
            (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash -ine $frozen[$path]) {
            throw "The frozen MXC candidate changed: $path"
        }
    }
}

# These tasks write separate outputs. Keep other Linux tests serial because they
# share backend state, run nested suites or measure host performance.
$independent = @('mxc-api', 'mxc-consumers')
$independent += if ($IsLinux) {
    @('mxc-errors', 'mxc-platform', 'mxc-ownership', 'mxc-telemetry')
} else {
    @('mxc-packaging', 'mxc-abi-generator')
}
Invoke-Batch ($remaining.Where({ $_ -in $independent })) -Workers 2
Assert-FrozenCandidate
foreach ($name in $remaining.Where({ $_ -notin $independent })) {
    Invoke-Batch @($name)
    Assert-FrozenCandidate
}

if ($results.Values.Where({ $_ -notin 0, 2 }).Count) { exit 1 }
if ($results.Values -contains 2) { exit 2 }
exit 0
