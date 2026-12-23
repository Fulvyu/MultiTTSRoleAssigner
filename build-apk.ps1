param(
    [ValidateSet('Release', 'Debug')]
    [string]$BuildType = 'Release',
    [switch]$SkipTests,
    [switch]$Online
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $projectRoot

# 仅在当前进程会话内按优先级探测 JDK 17 与 Android SDK，绝不修改系统环境变量
$portableRoot = if ($env:ANDROID_TOOLCHAIN_ROOT) {
    $env:ANDROID_TOOLCHAIN_ROOT
} elseif ($env:USERPROFILE) {
    Join-Path $env:USERPROFILE '.gemini\antigravity\scratch\_android_toolchain'
} else {
    $null
}
$jdkCandidates = @(
    @(
        $(if ($portableRoot) { Join-Path $portableRoot 'jdk17' }),
        'C:\Program Files\Android\Android Studio\jbr',
        $env:JAVA_HOME
    ) | Where-Object { $_ -and (Test-Path (Join-Path $_ 'bin\java.exe') -ErrorAction SilentlyContinue) }
)

if (-not $jdkCandidates) {
    throw '未找到 JDK 17（请安装 Android Studio 或配置 JAVA_HOME）'
}
$env:JAVA_HOME = $jdkCandidates[0]

# 从 local.properties 解析 sdk.dir 作为候选之一
$localPropsSdk = $null
$localPropsPath = Join-Path $projectRoot 'local.properties'
if (Test-Path $localPropsPath) {
    $sdkLine = Get-Content $localPropsPath | Where-Object { $_ -match '^\s*sdk\.dir\s*=' } | Select-Object -First 1
    if ($sdkLine) {
        $rawSdk = ($sdkLine -replace '^\s*sdk\.dir\s*=\s*', '').Trim() -replace '\\\\', '\' -replace '\\:', ':'
        if (Test-Path $rawSdk) {
            $localPropsSdk = $rawSdk
        }
    }
}

$sdkCandidates = @(
    @(
        $env:ANDROID_HOME,
        $localPropsSdk,
        (Join-Path $env:LOCALAPPDATA 'Android\Sdk'),
        $(if ($portableRoot) { Join-Path $portableRoot 'android-sdk' })
    ) | Where-Object { $_ -and (Test-Path $_) }
)

if (-not $sdkCandidates) {
    throw '未找到 Android SDK（请在 local.properties 中设置 sdk.dir 或配置 ANDROID_HOME）'
}
$env:ANDROID_HOME = $sdkCandidates[0]

# 若存在便携缓存且当前未显式指定缓存目录，优先复用以支持离线快速构建
if ($portableRoot -and (-not $env:GRADLE_USER_HOME) -and (Test-Path (Join-Path $portableRoot '.gradle'))) {
    $env:GRADLE_USER_HOME = Join-Path $portableRoot '.gradle'
}
if ($portableRoot -and (-not $env:ANDROID_USER_HOME) -and (Test-Path (Join-Path $portableRoot '.android'))) {
    $env:ANDROID_USER_HOME = Join-Path $portableRoot '.android'
}

$tasks = @()
if (-not $SkipTests) {
    $tasks += 'testDebugUnitTest'
}
$tasks += if ($BuildType -eq 'Debug') { 'assembleDebug' } else { 'assembleRelease' }

$gradleArgs = @() + $tasks + @('--no-daemon', '--console=plain')
if (-not $Online) {
    $gradleArgs += '--offline'
}

Write-Host "使用 JDK: $env:JAVA_HOME"
Write-Host "使用 SDK: $env:ANDROID_HOME"
Write-Host "构建类型: $BuildType"
Write-Host "执行任务: $($gradleArgs -join ' ')"

$gradlew = Join-Path $projectRoot 'gradlew.bat'
if (Test-Path $gradlew) {
    & $gradlew @gradleArgs
} else {
    $portableGradle = Join-Path $portableRoot 'gradle\bin\gradle.bat'
    if (-not (Test-Path $portableGradle)) {
        throw '未找到 gradlew.bat 或便携 Gradle'
    }
    & $portableGradle @gradleArgs
}

if ($LASTEXITCODE -ne 0) {
    exit $LASTEXITCODE
}

$releaseDir = Join-Path $projectRoot 'release'
New-Item -ItemType Directory -Force -Path $releaseDir | Out-Null

# 自动读取 app/build.gradle.kts 中的 versionName
$gradleBuildFile = Join-Path $projectRoot 'app\build.gradle.kts'
$appVersion = '8.0.4'
if (Test-Path $gradleBuildFile) {
    $verMatch = Select-String -Path $gradleBuildFile -Pattern 'versionName\s*=\s*"([^"]+)"' | Select-Object -First 1
    if ($verMatch -and $verMatch.Matches.Count -gt 0) {
        $appVersion = $verMatch.Matches[0].Groups[1].Value
    }
}

if ($BuildType -eq 'Debug') {
    $builtApk = Join-Path $projectRoot 'app\build\outputs\apk\debug\app-debug.apk'
    if (Test-Path $builtApk) {
        $outApk = Join-Path $releaseDir "MultiTTS听书助手-v$appVersion-debug.apk"
        Copy-Item -Force $builtApk $outApk
        $sizeMb = [Math]::Round((Get-Item $outApk).Length / 1MB, 2)
        Write-Host "构建完成！输出 Debug APK: $outApk ($sizeMb MB)"
    }
} else {
    $builtApk = Join-Path $projectRoot 'app\build\outputs\apk\release\app-release.apk'
    if (Test-Path $builtApk) {
        $outApk = Join-Path $releaseDir "MultiTTS听书助手-v$appVersion.apk"
        $latestApk = Join-Path $releaseDir 'MultiTTS听书助手-latest.apk'
        Copy-Item -Force $builtApk $outApk
        Copy-Item -Force $builtApk $latestApk
        $sizeMb = [Math]::Round((Get-Item $outApk).Length / 1MB, 2)
        Write-Host "构建完成！输出 Release APK: $outApk ($sizeMb MB)"
    }
}
