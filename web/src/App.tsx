import { useEffect, useMemo, useState } from 'react';
import {
  AlertTriangle,
  CheckCircle2,
  Code2,
  Cpu,
  FileCode2,
  Layers,
  RefreshCw,
  Search,
  ShieldAlert,
} from 'lucide-react';
import type { BackendCategory, ClassifiedFile, RepoFinding } from './engine/metalEngine';

interface AuditResponse {
  target: {
    minecraftVersion: string;
    forgeVersion: string;
    modVersion: string;
    mappings: string;
    javaToolchain: string;
    metalTarget: string;
  };
  counts: {
    javaClasses: number;
    metalClasses: number;
    hybridClasses: number;
    glOnlyClasses: number;
    mixinsDeclared: number;
  };
  jniParity: {
    javaCount: number;
    nativeCount: number;
    missingInNative: string[];
    missingInJava: string[];
  };
  findings: RepoFinding[];
  classified: ClassifiedFile[];
  browsableFiles: string[];
}

type TabKey = 'overview' | 'classes' | 'explorer';

export default function App() {
  const [audit, setAudit] = useState<AuditResponse | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [activeTab, setActiveTab] = useState<TabKey>('overview');
  const [categoryFilter, setCategoryFilter] = useState<'all' | BackendCategory>('all');
  const [searchQuery, setSearchQuery] = useState('');
  const [selectedFile, setSelectedFile] = useState<string>('src/main/java/com/metalmc/world/RenderSection.java');
  const [fileContent, setFileContent] = useState<string>('');
  const [fileLoading, setFileLoading] = useState(false);

  const loadAudit = async () => {
    setLoading(true);
    setError(null);
    try {
      const res = await fetch('/api/repo/audit');
      if (!res.ok) throw new Error(`Audit request failed (${res.status})`);
      const data = (await res.json()) as AuditResponse;
      setAudit(data);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Unable to load repository audit');
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    void loadAudit();
  }, []);

  useEffect(() => {
    if (!selectedFile) return;
    let cancelled = false;
    setFileLoading(true);
    fetch(`/api/repo/file?path=${encodeURIComponent(selectedFile)}`)
      .then((res) => (res.ok ? res.json() : Promise.reject(new Error('Failed to load file'))))
      .then((data: { content: string }) => {
        if (!cancelled) setFileContent(data.content);
      })
      .catch(() => {
        if (!cancelled) setFileContent('// Unable to load selected file.');
      })
      .finally(() => {
        if (!cancelled) setFileLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [selectedFile]);

  const filteredClasses = useMemo(() => {
    if (!audit) return [];
    const q = searchQuery.trim().toLowerCase();
    return audit.classified.filter((item) => {
      if (categoryFilter !== 'all' && item.category !== categoryFilter) return false;
      if (q && !item.path.toLowerCase().includes(q) && !item.notes.toLowerCase().includes(q)) {
        return false;
      }
      return true;
    });
  }, [audit, categoryFilter, searchQuery]);

  const filteredBrowsableFiles = useMemo(() => {
    if (!audit) return [];
    const q = searchQuery.trim().toLowerCase();
    if (!q) return audit.browsableFiles;
    return audit.browsableFiles.filter((f) => f.toLowerCase().includes(q));
  }, [audit, searchQuery]);

  const openInExplorer = (filePath: string) => {
    setSelectedFile(filePath);
    setActiveTab('explorer');
  };

  return (
    <div className="min-h-screen bg-slate-50 text-slate-900">
      <header className="border-b border-slate-200 bg-white">
        <div className="mx-auto flex max-w-7xl flex-wrap items-center justify-between gap-4 px-6 py-4">
          <div className="flex items-center gap-3">
            <div className="flex h-9 w-9 items-center justify-center rounded-lg bg-slate-900 text-white">
              <Cpu className="h-5 w-5" />
            </div>
            <div>
              <h1 className="text-lg font-semibold tracking-tight text-slate-900">
                MetalMC Workbench
              </h1>
              <p className="text-xs text-slate-500">
                Forge 1.20.1 · Apple Metal 2.4 (Intel x86_64) · Live Repository Audit
              </p>
            </div>
          </div>

          <div className="flex items-center gap-2">
            <nav aria-label="Primary sections" className="flex rounded-lg border border-slate-200 bg-slate-100 p-0.5">
              {(
                [
                  ['overview', 'Audit Overview'],
                  ['classes', 'Backend Classification'],
                  ['explorer', 'Source Explorer'],
                ] as const
              ).map(([key, label]) => (
                <button
                  key={key}
                  type="button"
                  onClick={() => setActiveTab(key)}
                  className={`rounded-md px-3 py-1.5 text-sm font-medium transition ${
                    activeTab === key
                      ? 'bg-white text-slate-900 shadow-xs'
                      : 'text-slate-600 hover:text-slate-900'
                  }`}
                >
                  {label}
                </button>
              ))}
            </nav>

            <button
              type="button"
              onClick={() => void loadAudit()}
              aria-label="Refresh repository audit"
              className="inline-flex items-center gap-1.5 rounded-lg border border-slate-200 bg-white px-3 py-1.5 text-sm font-medium text-slate-700 hover:bg-slate-50"
            >
              <RefreshCw className={`h-4 w-4 ${loading ? 'animate-spin' : ''}`} />
              Refresh
            </button>
          </div>
        </div>
      </header>

      <main className="mx-auto max-w-7xl px-6 py-6">
        {error && (
          <div className="mb-6 flex items-center gap-3 rounded-lg border border-red-200 bg-red-50 px-4 py-3 text-sm text-red-800">
            <AlertTriangle className="h-4 w-4 shrink-0" />
            <span>{error}</span>
          </div>
        )}

        {loading && !audit ? (
          <div className="rounded-xl border border-slate-200 bg-white p-8 text-sm text-slate-500">
            Scanning MetalMC repository sources…
          </div>
        ) : audit ? (
          <>
            {activeTab === 'overview' && (
              <div className="space-y-6">
                <section aria-label="Build summary" className="grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
                  <div className="rounded-xl border border-slate-200 bg-white p-4">
                    <div className="text-xs font-medium text-slate-500">Target Platform</div>
                    <div className="mt-1 text-base font-semibold text-slate-900">
                      MC {audit.target.minecraftVersion} / Forge {audit.target.forgeVersion}
                    </div>
                    <div className="mt-1 font-mono text-xs text-slate-500">
                      {audit.target.javaToolchain} · {audit.target.metalTarget}
                    </div>
                  </div>

                  <div className="rounded-xl border border-slate-200 bg-white p-4">
                    <div className="text-xs font-medium text-slate-500">Java Source Footprint</div>
                    <div className="mt-1 font-mono text-2xl font-semibold text-slate-900 tabular-nums">
                      {audit.counts.javaClasses}
                    </div>
                    <div className="mt-1 text-xs text-slate-500">
                      {audit.counts.metalClasses} Metal · {audit.counts.hybridClasses} Hybrid ·{' '}
                      {audit.counts.glOnlyClasses} GL/Blaze3D-only
                    </div>
                  </div>

                  <div className="rounded-xl border border-slate-200 bg-white p-4">
                    <div className="text-xs font-medium text-slate-500">JNI Bridge Parity</div>
                    <div className="mt-1 flex items-baseline gap-2">
                      <span className="font-mono text-2xl font-semibold text-slate-900 tabular-nums">
                        {audit.jniParity.javaCount}/{audit.jniParity.nativeCount}
                      </span>
                      {audit.jniParity.missingInNative.length === 0 &&
                      audit.jniParity.missingInJava.length === 0 ? (
                        <span className="inline-flex items-center gap-1 text-xs font-medium text-emerald-700">
                          <CheckCircle2 className="h-3.5 w-3.5" /> 1:1 matched
                        </span>
                      ) : (
                        <span className="text-xs font-medium text-amber-700">Mismatch detected</span>
                      )}
                    </div>
                    <div className="mt-1 text-xs text-slate-500">
                      MetalNative.java ↔ src/main/native/metalmc.mm
                    </div>
                  </div>

                  <div className="rounded-xl border border-slate-200 bg-white p-4">
                    <div className="text-xs font-medium text-slate-500">Compile Blockers</div>
                    <div className="mt-1 flex items-baseline gap-2">
                      <span
                        className={`font-mono text-2xl font-semibold tabular-nums ${
                          audit.findings.length > 0 ? 'text-red-700' : 'text-emerald-700'
                        }`}
                      >
                        {audit.findings.length}
                      </span>
                      <span className="text-xs text-slate-500">
                        {audit.counts.mixinsDeclared} mixins declared
                      </span>
                    </div>
                    <div className="mt-1 text-xs text-slate-500">
                      Static check on src/main/java
                    </div>
                  </div>
                </section>

                <section className="rounded-xl border border-slate-200 bg-white">
                  <div className="flex items-center justify-between border-b border-slate-200 px-5 py-3.5">
                    <div className="flex items-center gap-2">
                      <ShieldAlert className="h-4 w-4 text-red-600" />
                      <h2 className="text-sm font-semibold text-slate-900">
                        Detected Compilation Blockers
                      </h2>
                    </div>
                    <span className="font-mono text-xs text-slate-500">
                      {audit.findings.length} issue{audit.findings.length === 1 ? '' : 's'}
                    </span>
                  </div>

                  {audit.findings.length === 0 ? (
                    <div className="px-5 py-6 text-sm text-emerald-700">
                      No missing internal imports or undefined FrustumAccess methods detected.
                    </div>
                  ) : (
                    <ul className="divide-y divide-slate-200">
                      {audit.findings.map((finding) => (
                        <li
                          key={finding.id}
                          className="flex flex-wrap items-start justify-between gap-4 px-5 py-4"
                        >
                          <div className="space-y-1">
                            <div className="text-sm font-semibold text-slate-900">
                              {finding.title}
                            </div>
                            <p className="text-sm text-slate-600">{finding.detail}</p>
                            <div className="font-mono text-xs text-slate-500">
                              {finding.file}
                              {finding.line ? `:${finding.line}` : ''}
                            </div>
                          </div>
                          <button
                            type="button"
                            onClick={() => openInExplorer(finding.file)}
                            className="inline-flex items-center gap-1.5 rounded-lg border border-slate-200 bg-slate-50 px-3 py-1.5 text-xs font-medium text-slate-700 hover:bg-slate-100"
                          >
                            <Code2 className="h-3.5 w-3.5" />
                            Inspect source
                          </button>
                        </li>
                      ))}
                    </ul>
                  )}
                </section>

                <section className="rounded-xl border border-slate-200 bg-white p-5">
                  <div className="flex items-center gap-2">
                    <Layers className="h-4 w-4 text-slate-700" />
                    <h2 className="text-sm font-semibold text-slate-900">Build Configuration Files</h2>
                  </div>
                  <div className="mt-3 grid gap-3 md:grid-cols-3">
                    {[
                      {
                        file: 'build.gradle',
                        summary: 'ForgeGradle [6.0,6.2), Mixin 0.7.+, Java 17 toolchain, reobfJar; bundles prebuilt libmetalmc.dylib.',
                      },
                      {
                        file: 'gradle.properties',
                        summary: `MC ${audit.target.minecraftVersion}, Forge ${audit.target.forgeVersion}, mappings ${audit.target.mappings}, mod v${audit.target.modVersion}.`,
                      },
                      {
                        file: 'settings.gradle',
                        summary: 'Forge & SpongePowered Maven repos, foojay-resolver-convention 0.7.0, rootProject metalmc.',
                      },
                    ].map((cfg) => (
                      <button
                        key={cfg.file}
                        type="button"
                        onClick={() => openInExplorer(cfg.file)}
                        className="rounded-lg border border-slate-200 p-3.5 text-left transition hover:border-slate-300 hover:bg-slate-50"
                      >
                        <div className="font-mono text-xs font-semibold text-slate-900">
                          {cfg.file}
                        </div>
                        <p className="mt-1.5 text-xs leading-relaxed text-slate-600">{cfg.summary}</p>
                      </button>
                    ))}
                  </div>
                </section>
              </div>
            )}

            {activeTab === 'classes' && (
              <section className="rounded-xl border border-slate-200 bg-white">
                <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 px-5 py-3.5">
                  <div className="flex flex-wrap items-center gap-2">
                    {(
                      [
                        ['all', `All (${audit.counts.javaClasses})`],
                        ['metal', `Metal Backend (${audit.counts.metalClasses})`],
                        ['hybrid', `Hybrid (${audit.counts.hybridClasses})`],
                        ['gl-only', `GL / Blaze3D Only (${audit.counts.glOnlyClasses})`],
                      ] as const
                    ).map(([key, label]) => (
                      <button
                        key={key}
                        type="button"
                        onClick={() => setCategoryFilter(key)}
                        className={`rounded-md border px-2.5 py-1 text-xs font-medium transition ${
                          categoryFilter === key
                            ? 'border-slate-900 bg-slate-900 text-white'
                            : 'border-slate-200 bg-white text-slate-700 hover:bg-slate-50'
                        }`}
                      >
                        {label}
                      </button>
                    ))}
                  </div>

                  <label className="relative flex items-center">
                    <span className="sr-only">Filter classes</span>
                    <Search className="pointer-events-none absolute left-2.5 h-3.5 w-3.5 text-slate-400" />
                    <input
                      type="search"
                      value={searchQuery}
                      onChange={(e) => setSearchQuery(e.target.value)}
                      placeholder="Filter by class or note…"
                      className="w-64 rounded-lg border border-slate-200 bg-slate-50 py-1.5 pr-3 pl-8 text-xs text-slate-900 placeholder:text-slate-400 focus:border-slate-400 focus:bg-white focus:outline-none"
                    />
                  </label>
                </div>

                <div className="overflow-x-auto">
                  <table className="w-full border-collapse text-left text-xs">
                    <thead>
                      <tr className="border-b border-slate-200 bg-slate-50 text-slate-500">
                        <th className="px-5 py-2.5 font-medium">Class Path</th>
                        <th className="px-4 py-2.5 font-medium">Backend Role</th>
                        <th className="px-4 py-2.5 font-medium text-right">Lines</th>
                        <th className="px-5 py-2.5 font-medium">Notes</th>
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-slate-100">
                      {filteredClasses.map((item) => (
                        <tr key={item.path} className="hover:bg-slate-50">
                          <td className="px-5 py-2.5 font-mono">
                            <button
                              type="button"
                              onClick={() => openInExplorer(item.path)}
                              className="text-left text-slate-900 underline-offset-2 hover:underline"
                            >
                              {item.path.replace(/^src\/main\/java\/com\/metalmc\//, '')}
                            </button>
                          </td>
                          <td className="px-4 py-2.5 font-medium">
                            <span
                              className={
                                item.category === 'metal'
                                  ? 'text-blue-700'
                                  : item.category === 'hybrid'
                                  ? 'text-amber-700'
                                  : 'text-slate-600'
                              }
                            >
                              {item.category === 'metal'
                                ? 'Metal'
                                : item.category === 'hybrid'
                                ? 'Hybrid'
                                : 'GL / Blaze3D'}
                            </span>
                          </td>
                          <td className="px-4 py-2.5 text-right font-mono text-slate-500 tabular-nums">
                            {item.lines}
                          </td>
                          <td className="px-5 py-2.5 text-slate-600">{item.notes}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </section>
            )}

            {activeTab === 'explorer' && (
              <div className="grid gap-4 lg:grid-cols-12">
                <aside className="rounded-xl border border-slate-200 bg-white lg:col-span-4">
                  <div className="border-b border-slate-200 p-3">
                    <label className="relative flex items-center">
                      <span className="sr-only">Search repository files</span>
                      <Search className="pointer-events-none absolute left-2.5 h-3.5 w-3.5 text-slate-400" />
                      <input
                        type="search"
                        value={searchQuery}
                        onChange={(e) => setSearchQuery(e.target.value)}
                        placeholder="Filter repository files…"
                        className="w-full rounded-lg border border-slate-200 bg-slate-50 py-1.5 pr-3 pl-8 text-xs text-slate-900 placeholder:text-slate-400 focus:border-slate-400 focus:bg-white focus:outline-none"
                      />
                    </label>
                  </div>
                  <div className="max-h-[68vh] overflow-y-auto p-2">
                    {filteredBrowsableFiles.map((filePath) => (
                      <button
                        key={filePath}
                        type="button"
                        onClick={() => setSelectedFile(filePath)}
                        className={`flex w-full items-center gap-2 rounded-md px-2.5 py-1.5 text-left font-mono text-xs transition ${
                          selectedFile === filePath
                            ? 'bg-slate-900 text-white'
                            : 'text-slate-700 hover:bg-slate-100'
                        }`}
                      >
                        <FileCode2 className="h-3.5 w-3.5 shrink-0 opacity-70" />
                        <span className="truncate">{filePath}</span>
                      </button>
                    ))}
                  </div>
                </aside>

                <section className="flex flex-col rounded-xl border border-slate-200 bg-white lg:col-span-8">
                  <div className="flex items-center justify-between border-b border-slate-200 px-4 py-3">
                    <span className="font-mono text-xs font-semibold text-slate-900">
                      {selectedFile}
                    </span>
                    <span className="font-mono text-xs text-slate-500">
                      {fileLoading ? 'Loading…' : `${fileContent.split('\n').length} lines`}
                    </span>
                  </div>
                  <pre className="max-h-[68vh] overflow-auto p-4 font-mono text-xs leading-relaxed text-slate-800">
                    <code>{fileContent}</code>
                  </pre>
                </section>
              </div>
            )}
          </>
        ) : null}
      </main>
    </div>
  );
}
