import express from 'express';
import fs from 'node:fs/promises';
import path from 'node:path';
import { createServer as createViteServer } from 'vite';
import {
  classifyJavaSource,
  detectStaticFindings,
  extractJniParity,
  isAllowedRepoPath,
  type ClassifiedFile,
} from './web/src/engine/metalEngine.ts';

const ROOT_DIR = process.cwd();
const PORT = 3000;

async function collectFiles(relDir: string): Promise<string[]> {
  const absDir = path.join(ROOT_DIR, relDir);
  const results: string[] = [];
  let entries;
  try {
    entries = await fs.readdir(absDir, { withFileTypes: true });
  } catch {
    return results;
  }
  for (const entry of entries) {
    if (entry.name === 'graphify-out' || entry.name.startsWith('.')) continue;
    const childRel = path.posix.join(relDir, entry.name);
    if (entry.isDirectory()) {
      results.push(...(await collectFiles(childRel)));
    } else if (isAllowedRepoPath(childRel)) {
      results.push(childRel);
    }
  }
  return results.sort();
}

async function readSafeFile(relPath: string): Promise<string> {
  if (!isAllowedRepoPath(relPath)) {
    throw new Error('Forbidden path');
  }
  const resolved = path.resolve(ROOT_DIR, relPath);
  if (!resolved.startsWith(ROOT_DIR + path.sep)) {
    throw new Error('Forbidden path');
  }
  return fs.readFile(resolved, 'utf-8');
}

function parseGradleProperties(content: string): Record<string, string> {
  const out: Record<string, string> = {};
  for (const rawLine of content.split('\n')) {
    const line = rawLine.trim();
    if (!line || line.startsWith('#')) continue;
    const eq = line.indexOf('=');
    if (eq > 0) {
      out[line.slice(0, eq).trim()] = line.slice(eq + 1).trim();
    }
  }
  return out;
}

async function buildAuditPayload() {
  const [gradlePropsText, metalNativeText, metalMmText, mixinsJsonText, javaFiles, nativeFiles, resourceFiles] =
    await Promise.all([
      readSafeFile('gradle.properties').catch(() => ''),
      readSafeFile('src/main/java/com/metalmc/nativebridge/MetalNative.java').catch(() => ''),
      readSafeFile('src/main/native/metalmc.mm').catch(() => ''),
      readSafeFile('src/main/resources/metalmc.mixins.json').catch(() => '{}'),
      collectFiles('src/main/java'),
      collectFiles('src/main/native'),
      collectFiles('src/main/resources'),
    ]);

  const filesByPath: Record<string, string> = {};
  const classified: ClassifiedFile[] = [];

  for (const relPath of javaFiles) {
    if (!relPath.endsWith('.java')) continue;
    const content = await readSafeFile(relPath);
    filesByPath[relPath] = content;
    classified.push(classifyJavaSource(relPath, content));
  }

  const jniParity = extractJniParity(metalNativeText, metalMmText);
  const findings = detectStaticFindings(filesByPath);
  const gradleProps = parseGradleProperties(gradlePropsText);

  let declaredMixins: string[] = [];
  try {
    const parsed = JSON.parse(mixinsJsonText) as { client?: string[]; mixins?: string[] };
    declaredMixins = [...(parsed.client ?? []), ...(parsed.mixins ?? [])];
  } catch {
    declaredMixins = [];
  }

  const browsableFiles = [
    'build.gradle',
    'gradle.properties',
    'settings.gradle',
    ...nativeFiles,
    ...resourceFiles,
    ...javaFiles,
  ].filter((p) => isAllowedRepoPath(p));

  return {
    target: {
      minecraftVersion: gradleProps.minecraft_version ?? '1.20.1',
      forgeVersion: gradleProps.forge_version ?? '47.4.0',
      modVersion: gradleProps.mod_version ?? '1.0.0',
      mappings: `${gradleProps.mapping_channel ?? 'official'} ${gradleProps.mapping_version ?? '1.20.1'}`,
      javaToolchain: 'Java 17',
      metalTarget: 'Apple Metal 2.4 (Intel x86_64)',
    },
    counts: {
      javaClasses: classified.length,
      metalClasses: classified.filter((c) => c.category === 'metal').length,
      hybridClasses: classified.filter((c) => c.category === 'hybrid').length,
      glOnlyClasses: classified.filter((c) => c.category === 'gl-only').length,
      mixinsDeclared: declaredMixins.length,
    },
    jniParity,
    findings,
    classified,
    browsableFiles,
  };
}

async function startServer() {
  const app = express();

  app.get('/api/health', (_req, res) => {
    res.json({ status: 'ok' });
  });

  app.get('/api/repo/audit', async (_req, res) => {
    try {
      const data = await buildAuditPayload();
      res.json(data);
    } catch (err) {
      res.status(500).json({ error: err instanceof Error ? err.message : 'Failed to analyze repository' });
    }
  });

  app.get('/api/repo/file', async (req, res) => {
    const relPath = typeof req.query.path === 'string' ? req.query.path : '';
    if (!isAllowedRepoPath(relPath)) {
      res.status(400).json({ error: 'Invalid or disallowed file path' });
      return;
    }
    try {
      const content = await readSafeFile(relPath);
      res.json({ path: relPath, content });
    } catch {
      res.status(404).json({ error: 'File not found' });
    }
  });

  if (process.env.NODE_ENV !== 'production') {
    const vite = await createViteServer({
      server: { middlewareMode: true, hmr: false },
      appType: 'spa',
    });
    app.use(vite.middlewares);
  } else {
    const distDir = path.join(ROOT_DIR, 'dist');
    app.use(express.static(distDir));
    app.get('*', (_req, res) => {
      res.sendFile(path.join(distDir, 'index.html'));
    });
  }

  app.listen(PORT, '0.0.0.0', () => {
    console.log(`MetalMC Workbench listening on http://0.0.0.0:${PORT}`);
  });
}

startServer().catch((err) => {
  console.error('Failed to start server:', err);
  process.exit(1);
});
