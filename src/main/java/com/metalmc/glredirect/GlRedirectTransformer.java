package com.metalmc.glredirect;

import cpw.mods.modlauncher.api.ITransformer;
import cpw.mods.modlauncher.api.ITransformerVotingContext;
import cpw.mods.modlauncher.api.TransformerVoteResult;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.objectweb.asm.tree.ClassNode;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

public final class GlRedirectTransformer implements ITransformer<ClassNode> {
    public static final String RESOLVED_FLAG = "metalmc.glRedirect.resolved";
    public static final String CLIENT_FLAG = "metalmc.glRedirect.client";
    public static final String BACKEND_FLAG = "metalmc.glRedirect.metalBackend";
    private static final Logger LOGGER = LogManager.getLogger("MetalMCGLRedirect");

    private final GlRedirectRules rules;
    private final GlCallRewriter rewriter;
    private final Set<Target> targets;
    private final Set<String> redirectTargets;
    private final MigrationRules migrationRules;
    private final Set<String> migrationTargets;

    public GlRedirectTransformer(
            GlRedirectRules rules,
            Set<String> redirectTargets,
            MigrationRules migrationRules,
            Set<String> migrationTargets
    ) {
        this.rules = rules;
        this.rewriter = new GlCallRewriter(rules);
        this.redirectTargets = Collections.unmodifiableSet(new LinkedHashSet<>(redirectTargets));
        this.migrationRules = migrationRules;
        this.migrationTargets = Collections.unmodifiableSet(new LinkedHashSet<>(migrationTargets));

        Set<Target> allTargets = new LinkedHashSet<>();
        for (String name : this.redirectTargets) {
            allTargets.add(Target.targetClass(name));
        }
        for (String name : this.migrationTargets) {
            allTargets.add(Target.targetClass(name));
        }
        this.targets = Collections.unmodifiableSet(allTargets);
    }

    @Override
    public ClassNode transform(ClassNode input, ITransformerVotingContext context) {
        String dotName = input.name == null ? "" : input.name.replace('/', '.');
        ClassNode current = input;

        if (migrationRules != null && migrationTargets.contains(dotName)) {
            try {
                ClassNode migrated = ClassMigration.rewrite(migrationRules, current);
                if (migrated != null) {
                    current = migrated;
                    LOGGER.debug("METALMC_TYPE_MIGRATION rewrote {}", dotName);
                }
            } catch (RuntimeException e) {
                LOGGER.warn("METALMC_TYPE_MIGRATION failed for {}", dotName, e);
            }
        }

        if (!redirectTargets.contains(dotName)) {
            return current;
        }

        String gateReason = gate(dotName);
        if (gateReason != null) {
            GlRedirectStats.skipped(gateReason);
            return current;
        }

        GlCallRewriter.Result result = rewriter.rewrite(current);
        switch (result.outcome()) {
            case REWRITTEN -> {
                int sites = result.direct() + result.ldc() + result.indy();
                GlRedirectStats.processed(sites, result.capabilities());
                LOGGER.debug(
                        "METALMC_GL_REDIRECT rewrote {} (direct={}, ldc={}, indy={}, caps={})",
                        dotName,
                        result.direct(),
                        result.ldc(),
                        result.indy(),
                        result.capabilities()
                );
            }
            case INCOMPLETE -> {
                GlRedirectStats.incomplete(result.unmapped() + result.unsupported());
                LOGGER.warn(
                        "METALMC_GL_REDIRECT_MISSING {} unmapped={} unsupported={} missing={}",
                        dotName,
                        result.unmapped(),
                        result.unsupported(),
                        result.missing()
                );
            }
            case NO_GL -> {
            }
        }
        return current;
    }

    @Override
    public TransformerVoteResult castVote(ITransformerVotingContext context) {
        return TransformerVoteResult.YES;
    }

    @Override
    public Set<Target> targets() {
        return targets;
    }

    @Override
    public String[] labels() {
        return new String[]{"metalmc_gl_redirect"};
    }

    private String gate(String dotName) {
        if (!Boolean.getBoolean(RESOLVED_FLAG)) {
            return "unresolved";
        }
        if (!Boolean.getBoolean(CLIENT_FLAG)) {
            return "not-client";
        }
        if (!Boolean.getBoolean(BACKEND_FLAG)) {
            return "no-metal-backend";
        }
        GlRedirectRules.Exclusion exclusion = rules.exclusionFor(dotName);
        if (exclusion != null) {
            return "excluded:" + exclusion.id();
        }
        return null;
    }
}
