import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

const projectRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const androidDir = path.join(projectRoot, 'android');
const isWindows = process.platform === 'win32';
const wrapper = isWindows ? 'gradlew.bat' : 'gradlew';
const gradleArgs = process.argv.slice(2);

if (gradleArgs.length === 0) {
  console.error('Usage: node tools/android-build.mjs <Gradle task> [Gradle options...]');
  process.exit(2);
}

function readGradleJavaHome(filePath) {
  if (!fs.existsSync(filePath)) return null;
  for (const line of fs.readFileSync(filePath, 'utf8').split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith('#')) continue;
    const match = /^org\.gradle\.java\.home\s*=\s*(.+)$/.exec(trimmed);
    if (match) return match[1].trim();
  }
  return null;
}

function javaMajorVersion(javaBin) {
  const probe = spawnSync(javaBin, ['-version'], { encoding: 'utf8' });
  const text = `${probe.stdout || ''}\n${probe.stderr || ''}`;
  const match = /version\s+"(\d+)(?:\.(\d+))?/i.exec(text);
  if (!match) return null;
  const major = Number(match[1]);
  return major === 1 && match[2] ? Number(match[2]) : major;
}

function ensureJdk21() {
  const cliJavaHome = gradleArgs.find((arg) => arg.startsWith('-Dorg.gradle.java.home='))?.split('=')[1];
  const configuredHome =
    cliJavaHome ||
    readGradleJavaHome(path.join(androidDir, 'gradle.properties')) ||
    readGradleJavaHome(path.join(os.homedir(), '.gradle', 'gradle.properties')) ||
    process.env.JAVA_HOME ||
    '';

  const javaExe = configuredHome
    ? path.join(configuredHome, 'bin', isWindows ? 'java.exe' : 'java')
    : 'java';

  if (configuredHome && !fs.existsSync(javaExe)) {
    console.error(`Configured JDK path does not exist: ${configuredHome}. Android builds require JDK 21.`);
    process.exit(1);
  }
  const major = javaMajorVersion(javaExe);
  if (major !== null && major < 21) {
    console.error(
      `Android builds require JDK 21 (Capacitor 7 / AGP 9.1), found JDK ${major} via ${configuredHome || 'PATH'}. ` +
      'Set JAVA_HOME or ~/.gradle/gradle.properties org.gradle.java.home.',
    );
    process.exit(1);
  }
}

ensureJdk21();

const command = isWindows ? wrapper : 'sh';
const commandArgs = isWindows ? gradleArgs : [wrapper, ...gradleArgs];
const result = spawnSync(command, commandArgs, {
  cwd: androidDir,
  stdio: 'inherit',
  // Windows requires a shell to launch .bat files; use a cwd-relative path so
  // project directory spaces do not become part of the shell command path.
  shell: isWindows,
});

if (result.error) {
  console.error(`Could not start Gradle wrapper: ${result.error.message}`);
  process.exit(1);
}

if (result.signal) {
  console.error(`Gradle wrapper terminated by ${result.signal}`);
  process.exit(1);
}

process.exit(result.status ?? 1);
