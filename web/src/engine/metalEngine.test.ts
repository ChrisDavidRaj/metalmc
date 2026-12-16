import test from 'node:test';
import assert from 'node:assert/strict';
import {
  classifyJavaSource,
  detectStaticFindings,
  extractJniParity,
  isAllowedRepoPath,
} from './metalEngine';

test('isAllowedRepoPath blocks traversal and secret files while allowing mod sources', () => {
  assert.equal(isAllowedRepoPath('build.gradle'), true);
  assert.equal(isAllowedRepoPath('src/main/java/com/metalmc/MetalMCMod.java'), true);
  assert.equal(isAllowedRepoPath('docs/KNOWN_GAPS.md'), true);
  assert.equal(isAllowedRepoPath('../etc/passwd'), false);
  assert.equal(isAllowedRepoPath('.env'), false);
  assert.equal(isAllowedRepoPath('debug.keystore'), false);
  assert.equal(isAllowedRepoPath('src/main/resources/natives/macos/x86_64/libmetalmc.dylib'), false);
});

test('classifyJavaSource distinguishes metal, hybrid, and gl-only files', () => {
  const metal = classifyJavaSource(
    'src/main/java/com/metalmc/render/MDrawer.java',
    'class MDrawer { void draw() { MetalNative.flushCommands(0, 0, 0); } }'
  );
  assert.equal(metal.category, 'metal');

  const hybrid = classifyJavaSource(
    'src/main/java/com/metalmc/mixin/GlStateManagerMixin.java',
    'class GlStateManagerMixin { void f() { MRenderSystem.setDepthTest(true); } }'
  );
  assert.equal(hybrid.category, 'hybrid');

  const glOnly = classifyJavaSource(
    'src/main/java/com/metalmc/mixin/compat/GL11Mixin.java',
    'import org.lwjgl.opengl.GL11;\nclass GL11Mixin {}'
  );
  assert.equal(glOnly.category, 'gl-only');
});

test('extractJniParity finds matching and missing JNI bindings', () => {
  const javaSrc = `
    public static native long init(long w);
    public static native void endFrame(long ctx);
  `;
  const mmSrc = `
    JNIEXPORT jlong JNICALL Java_com_metalmc_nativebridge_MetalNative_init(JNIEnv* e) {}
  `;
  const parity = extractJniParity(javaSrc, mmSrc);
  assert.equal(parity.javaCount, 2);
  assert.equal(parity.nativeCount, 1);
  assert.deepEqual(parity.missingInNative, ['endFrame']);
  assert.deepEqual(parity.missingInJava, []);
});

test('detectStaticFindings catches missing imports and missing FrustumAccess method', () => {
  const findings = detectStaticFindings({
    'src/main/java/com/metalmc/world/RenderSection.java':
      'package com.metalmc.world;\nimport com.metalmc.world.build.task.ChunkTask;\npublic class RenderSection {}',
    'src/main/java/com/metalmc/world/ChunkArea.java':
      'package com.metalmc.world;\nclass ChunkArea { int f() { return frustum.metalmc$intersectAab(0,0,0,1,1,1); } }',
    'src/main/java/com/metalmc/world/MWorldRenderer.java':
      'package com.metalmc.world;\npublic class MWorldRenderer { public interface FrustumAccess { boolean metalmc$testAabb(float a, float b, float c, float d, float e, float f); } }',
  });
  assert.equal(findings.length, 2);
  assert.equal(findings[0].severity, 'error');
  assert.equal(findings[1].severity, 'error');
});
