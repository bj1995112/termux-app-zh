package com.termux.app.activities;

import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Pure-logic tests for the version-data refresh fixes: latest
 *  derivation from histories and per-agent history cache freshness. */
public class AiAgentVersionDataTest {

    private static AiAgentUtils.HistoryResult history(String... versions) {
        java.util.List<AiAgentUtils.VersionEntry> entries = new java.util.ArrayList<>();
        for (String version : versions) {
            entries.add(new AiAgentUtils.VersionEntry(version, "2026-12-01"));
        }
        return new AiAgentUtils.HistoryResult(entries, "");
    }

    @Test
    public void latestDerivableOnlyWhenSourcesMatch() {
        // Same source for latest and history.
        Assert.assertTrue(AiAgentUtils.latestDerivableFromHistory("codex"));
        Assert.assertTrue(AiAgentUtils.latestDerivableFromHistory("pi"));
        Assert.assertTrue(AiAgentUtils.latestDerivableFromHistory("dsh"));
        Assert.assertTrue(AiAgentUtils.latestDerivableFromHistory("opencode"));
        Assert.assertTrue(AiAgentUtils.latestDerivableFromHistory("hermes"));
        // Different sources: claude latest is a plain-text file (history
        // is npm), agy latest is the installer manifest (history is
        // GitHub releases).
        Assert.assertFalse(AiAgentUtils.latestDerivableFromHistory("claude"));
        Assert.assertFalse(AiAgentUtils.latestDerivableFromHistory("agy"));
        Assert.assertFalse(AiAgentUtils.latestDerivableFromHistory(null));
        Assert.assertFalse(AiAgentUtils.latestDerivableFromHistory("unknown"));
    }

    @Test
    public void deriveLatestTakesHistoryTopAndSkipsFailures() {
        Map<String, AiAgentUtils.HistoryResult> results = new HashMap<>();
        results.put("codex", history("0.172.0", "0.171.0"));
        results.put("pi", history("1.7.0"));
        // Not derivable even with a good history.
        results.put("claude", history("2.1.331"));
        results.put("agy", history("1.5.15"));
        // Failed / empty histories contribute nothing.
        results.put("dsh", AiAgentUtils.HistoryResult.failure("http-403"));
        results.put("opencode", history());
        results.put("hermes", null);

        Map<String, String> derived = AiAgentUtils.deriveLatestFromHistories(results);
        Assert.assertEquals("0.172.0", derived.get("codex"));
        Assert.assertEquals("1.7.0", derived.get("pi"));
        Assert.assertEquals(2, derived.size());
        Assert.assertTrue(AiAgentUtils.deriveLatestFromHistories(null).isEmpty());
    }

    @Test
    public void stableOnlyFilterSkipsCodexAlphaAndPlatformVariants() {
        // @openai/codex publishes alpha builds and per-platform
        // variants alongside plain stable releases; only the plain
        // stable versions may be offered.
        Assert.assertTrue(AiAgentUtils.npmVersionAccepted(
            "0.180.0", AiAgentUtils.NpmVersionFilter.STABLE_ONLY));
        Assert.assertTrue(AiAgentUtils.npmVersionAccepted(
            "0.179.1", AiAgentUtils.NpmVersionFilter.STABLE_ONLY));
        Assert.assertFalse(AiAgentUtils.npmVersionAccepted(
            "0.181.0-alpha.24", AiAgentUtils.NpmVersionFilter.STABLE_ONLY));
        Assert.assertFalse(AiAgentUtils.npmVersionAccepted(
            "0.180.0-linux-arm64", AiAgentUtils.NpmVersionFilter.STABLE_ONLY));
        Assert.assertFalse(AiAgentUtils.npmVersionAccepted(
            "0.180.0-darwin-arm64", AiAgentUtils.NpmVersionFilter.STABLE_ONLY));
    }

    @Test
    public void otherFiltersKeepPrereleases() {
        // dsh legitimately ships prereleases as its newest version:
        // the ALL filter must keep them (stable-only is codex-only).
        Assert.assertTrue(AiAgentUtils.npmVersionAccepted(
            "0.2.3-alpha.3", AiAgentUtils.NpmVersionFilter.ALL));
        Assert.assertTrue(AiAgentUtils.npmVersionAccepted(
            "0.4.0-rc.1", AiAgentUtils.NpmVersionFilter.ALL));
        // OpenCode dev builds are dropped, its prereleases are not.
        Assert.assertFalse(AiAgentUtils.npmVersionAccepted(
            "0.0.0-dev-20261201", AiAgentUtils.NpmVersionFilter.SKIP_DEV));
        Assert.assertTrue(AiAgentUtils.npmVersionAccepted(
            "2.6.7", AiAgentUtils.NpmVersionFilter.SKIP_DEV));
        Assert.assertFalse(AiAgentUtils.npmVersionAccepted(
            null, AiAgentUtils.NpmVersionFilter.ALL));
        Assert.assertFalse(AiAgentUtils.npmVersionAccepted(
            "", AiAgentUtils.NpmVersionFilter.STABLE_ONLY));
    }

    @Test
    public void historyFreshnessIsPerAgent() {
        long now = 1_800_000_000_000L;
        long hour = 60L * 60L * 1000L;
        Map<String, List<AiAgentUtils.VersionEntry>> history = new HashMap<>();
        history.put("codex", Collections.singletonList(
            new AiAgentUtils.VersionEntry("0.172.0", "2026-12-01")));
        history.put("pi", Collections.singletonList(
            new AiAgentUtils.VersionEntry("1.7.0", "2026-12-01")));
        Map<String, Long> times = new HashMap<>();
        times.put("codex", now - hour);          // fresh
        times.put("pi", now - 25 * hour);        // stale, despite codex
        AiAgentUtils.UpdateCache cache = new AiAgentUtils.UpdateCache(
            now, new HashMap<>(), now - hour, times, history);

        Assert.assertEquals(now - hour, cache.historyCheckedAtFor("codex"));
        Assert.assertEquals(now - 25 * hour, cache.historyCheckedAtFor("pi"));
        Assert.assertTrue(AiAgentUtils.isHistoryCacheValidAt(
            cache.historyCheckedAtFor("codex"), now));
        Assert.assertFalse(AiAgentUtils.isHistoryCacheValidAt(
            cache.historyCheckedAtFor("pi"), now));
        // Unknown agent: no timestamp, never fresh.
        Assert.assertEquals(0, cache.historyCheckedAtFor("agy"));
        Assert.assertFalse(AiAgentUtils.isHistoryCacheValidAt(0, now));
    }

    @Test
    public void legacyGlobalTimestampAppliesToExistingEntriesOnly() {
        long global = 1_800_000_000_000L;
        Map<String, List<AiAgentUtils.VersionEntry>> history = new HashMap<>();
        history.put("codex", Arrays.asList(
            new AiAgentUtils.VersionEntry("0.171.0", "2026-11-20")));
        // Old-format cache: no per-agent map at all.
        AiAgentUtils.UpdateCache cache = new AiAgentUtils.UpdateCache(
            global, new HashMap<>(), global, null, history);
        Assert.assertEquals(global, cache.historyCheckedAtFor("codex"));
        Assert.assertEquals(0, cache.historyCheckedAtFor("pi"));
    }
}
