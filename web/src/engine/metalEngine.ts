export type BackendCategory = 'metal' | 'hybrid' | 'gl-only';

export interface ClassifiedFile {
  path: string;
  lines: number;
  category: BackendCategory;
  isMixin: boolean;
  notes: string;
}

export interface RepoFinding {
  id: string;
  severity: 'error' | 'warning' | 'info';
  file: string;
  line?: number;
  title: string;
  detail: string;
}

const ALLOWED_ROOT_FILES = new Set([
  'build.gradle',
  'gradle.properties',
  'settings.gradle',
  'README.md',
]);

const ALLOWED_DIR_PREFIXES = ['src/main/', 'docs/'];

export function isAllowedRepoPath(relPath: string): boolean {
  if (!relPath || typeof relPath !== 'string') return false;
  if (relPath.includes('\0') || relPath.startsWith('/') || relPath.includes('\\')) return false;
  const normalized = relPath.replace(/^\.\//, '');
  const segments = normalized.split('/');
  if (segments.some((s) => s === '' || s === '.' || s === '..')) return false;
  if (segments.some((s) => s.startsWith('.'))) return false;
  if (normalized.endsWith('.dylib') || normalized.endsWith('.jar') || normalized.endsWith('.docx')) {
    return false;
  }
  if (ALLOWED_ROOT_FILES.has(normalized)) return true;
  return ALLOWED_DIR_PREFIXES.some((prefix) => normalized.startsWith(prefix));
}

const METAL_SYMBOL_RE =
  /\b(MetalNative|MRenderSystem|MCommandEncoder|MTextureManager|MTexture|MTextureSelector|MBuffer|MRingBuffer|MappedBuffer|MPipeline|MPipelineCache|MShaderProgram|MRenderTarget|MWorldRenderer|MDrawer|MUniformManager|MUploadManager|MAreaBuffer|MDrawBuffers|MVBO|ChunkArea|MDepthStencilCache)\b/;

const RAW_GL_RE =
  /\b(org\.lwjgl\.opengl\.GL|GL11|GL14|GL15|GL20|GL30|GlStateManager)\b/;

export function classifyJavaSource(relPath: string, content: string): ClassifiedFile {
  const lines = content.split('\n').length;
  const isMixin = relPath.includes('/mixin/');
  const hasMetal = METAL_SYMBOL_RE.test(content);
  const hasRawGl = RAW_GL_RE.test(content);

  if (relPath.endsWith('GlStateManagerMixin.java')) {
    return {
      path: relPath,
      lines,
      category: 'hybrid',
      isMixin,
      notes: 'Routes state/textures/FBOs to Metal while cancelling raw GL shaders, VBOs, and draw calls',
    };
  }

  if (hasMetal) {
    return {
      path: relPath,
      lines,
      category: hasRawGl && isMixin ? 'hybrid' : 'metal',
      isMixin,
      notes: isMixin
        ? 'Intercepts Minecraft/Blaze3D calls and delegates to Metal backend'
        : 'Implements Metal 2.4 backend state, memory, or rendering pipeline',
    };
  }

  if (relPath.includes('/mixin/compat/')) {
    return {
      path: relPath,
      lines,
      category: 'gl-only',
      isMixin,
      notes: 'LWJGL OpenGL compatibility stub cancelling raw GL calls under GLFW_NO_API',
    };
  }

  return {
    path: relPath,
    lines,
    category: 'gl-only',
    isMixin,
    notes: isMixin
      ? 'Blaze3D/Forge/JOML hook or GL-disabling stub (no direct Metal backend calls)'
      : 'Utility, guard, or unwired data structure without Metal native calls',
  };
}

export function extractJniParity(metalNativeJava: string, metalMm: string): {
  javaCount: number;
  nativeCount: number;
  missingInNative: string[];
  missingInJava: string[];
} {
  const javaMethods = new Set<string>();
  const javaRe = /public\s+static\s+native\s+[\w\[\]<>]+\s+(\w+)\s*\(/g;
  let m: RegExpExecArray | null;
  while ((m = javaRe.exec(metalNativeJava)) !== null) {
    javaMethods.add(m[1]);
  }

  const nativeMethods = new Set<string>();
  const nativeRe = /Java_com_metalmc_nativebridge_MetalNative_(\w+)\s*\(/g;
  while ((m = nativeRe.exec(metalMm)) !== null) {
    nativeMethods.add(m[1]);
  }

  const missingInNative = [...javaMethods].filter((name) => !nativeMethods.has(name)).sort();
  const missingInJava = [...nativeMethods].filter((name) => !javaMethods.has(name)).sort();

  return {
    javaCount: javaMethods.size,
    nativeCount: nativeMethods.size,
    missingInNative,
    missingInJava,
  };
}

export function detectStaticFindings(filesByPath: Record<string, string>): RepoFinding[] {
  const findings: RepoFinding[] = [];
  const allJavaPaths = new Set(
    Object.keys(filesByPath).filter((p) => p.startsWith('src/main/java/') && p.endsWith('.java'))
  );

  for (const [relPath, content] of Object.entries(filesByPath)) {
    if (!relPath.startsWith('src/main/java/') || !relPath.endsWith('.java')) continue;
    const lines = content.split('\n');
    lines.forEach((line, idx) => {
      const impMatch = line.match(/^import\s+(com\.metalmc\.[\w.]+);/);
      if (impMatch) {
        const expected = `src/main/java/${impMatch[1].replace(/\./g, '/')}.java`;
        const parent = `src/main/java/${impMatch[1].split('.').slice(0, -1).join('/')}.java`;
        if (!allJavaPaths.has(expected) && !allJavaPaths.has(parent)) {
          findings.push({
            id: `missing-import:${relPath}:${idx + 1}`,
            severity: 'error',
            file: relPath,
            line: idx + 1,
            title: `Missing class ${impMatch[1]}`,
            detail: `Imported in ${relPath}:${idx + 1} but no matching Java source exists in src/main/java.`,
          });
        }
      }
      if (line.includes('metalmc$intersectAab')) {
        const frustumAccess = filesByPath['src/main/java/com/metalmc/world/MWorldRenderer.java'] ?? '';
        if (!frustumAccess.includes('metalmc$intersectAab')) {
          findings.push({
            id: `missing-method:${relPath}:${idx + 1}`,
            severity: 'error',
            file: relPath,
            line: idx + 1,
            title: 'Undefined method metalmc$intersectAab on FrustumAccess',
            detail: 'MWorldRenderer.FrustumAccess only declares metalmc$testAabb; FrustumMixin does not implement metalmc$intersectAab.',
          });
        }
      }
    });
  }

  return findings;
}
