import fs from 'node:fs';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

function listDocFiles(repoRoot = root) {
  const tracked = execFileSync('git', ['ls-files'], { cwd: repoRoot, encoding: 'utf8' })
    .split(/\r?\n/)
    .filter(Boolean);
  return tracked.filter(
    (rel) =>
      rel.endsWith('.md') &&
      !rel.startsWith('.agents/') &&
      !rel.startsWith('.claude/') &&
      !rel.startsWith('listening/cherina-pod/'),
  );
}

function maskCode(markdown) {
  const lines = markdown.split(/\r?\n/);
  let inFence = false;
  let fenceChar = '';
  let fenceLen = 0;
  return lines.map((line) => {
    const trimmed = line.trimStart();
    const fence = /^(`{3,}|~{3,})/.exec(trimmed);
    if (fence) {
      const marker = fence[1];
      if (!inFence) {
        inFence = true;
        fenceChar = marker[0];
        fenceLen = marker.length;
        return '';
      }
      if (marker[0] === fenceChar && marker.length >= fenceLen && /^(`{3,}|~{3,})\s*$/.test(trimmed)) {
        inFence = false;
        return '';
      }
    }
    if (inFence) return '';
    return line.replace(/`[^`\n]+`/g, (span) => ' '.repeat(span.length));
  });
}

export function findBrokenDocLinks(repoRoot = root) {
  const broken = [];
  const mdFiles = listDocFiles(repoRoot);
  const linkRe = /!?\[[^\]]*\]\(([^)]+)\)/g;

  for (const rel of mdFiles) {
    const abs = path.join(repoRoot, rel);
    if (!fs.existsSync(abs)) continue;
    const content = fs.readFileSync(abs, 'utf8');
    const maskedLines = maskCode(content);
    maskedLines.forEach((line, idx) => {
      linkRe.lastIndex = 0;
      let match;
      while ((match = linkRe.exec(line)) !== null) {
        let rawTarget = match[1].trim();
        if (rawTarget.startsWith('<') && rawTarget.endsWith('>')) {
          rawTarget = rawTarget.slice(1, -1).trim();
        } else {
          const titleSplit = /^(\S+)\s+["'(].*$/.exec(rawTarget);
          if (titleSplit) rawTarget = titleSplit[1];
        }
        if (
          !rawTarget ||
          rawTarget.startsWith('#') ||
          /^(https?:|mailto:|file:|data:|tel:)/i.test(rawTarget)
        ) {
          continue;
        }
        const cleanPath = rawTarget.split('#')[0].split('?')[0];
        if (!cleanPath) continue;
        const decoded = decodeURIComponent(cleanPath);
        const resolved = path.resolve(path.dirname(abs), decoded);
        if (!fs.existsSync(resolved)) {
          broken.push({
            file: rel,
            line: idx + 1,
            target: rawTarget,
            resolved: path.relative(repoRoot, resolved),
          });
        }
      }
    });
  }
  return broken;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const broken = findBrokenDocLinks(root);
  if (broken.length > 0) {
    for (const item of broken) {
      console.error(`${item.file}:${item.line} -> broken link "${item.target}" (resolved: ${item.resolved})`);
    }
    process.exit(1);
  }
  const checked = listDocFiles(root).length;
  console.log(`Doc links valid across ${checked} markdown files.`);
}
