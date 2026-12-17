package org.mage.test.LLM;

import mage.constants.RangeOfInfluence;
import mage.player.llm.LLMConfig;
import mage.players.LLMPlayerConfig;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;

/**
 * Pins the default: bot personalities are OFF unless explicitly enabled.
 *
 * <p>Rationale: a personality section adds prompt noise and confounds
 * model-vs-model comparison. The feature remains available — a seat can still
 * opt in with {@code personalityEnabled=true} (web/desktop UI, seat config) or
 * the server can with {@code -Dxmage.llm[2].personality_enabled=true}.</p>
 *
 * <p>Both defaults must agree: {@link LLMConfig} (runtime/server default) and
 * {@link LLMPlayerConfig#defaults()} (desktop/web dialog defaults). A null
 * per-seat override means "leave the server default alone".</p>
 */
public class LLMPersonalityDefaultTest {

    private static final String OLLAMA_ENDPOINT = "http://localhost:11434/v1/chat/completions";

    @BeforeClass
    public static void checkLLMAvailable() {
        // Stub-only: no live model call happens. Construction gates endpoint
        // detection on isTestHarness(), so no Ollama reachability is required.
        Assume.assumeFalse("LLM tests skipped (set -Dxmage.llm.skip=false to run)",
                Boolean.getBoolean("xmage.llm.skip"));
    }

    @Test
    public void runtimeConfigDefaultsPersonalityOff() {
        Assert.assertFalse("LLMConfig.personalityEnabled must default to false",
                new LLMConfig().isPersonalityEnabled());
    }

    @Test
    public void desktopDefaultsMirrorPersonalityOff() {
        LLMPlayerConfig d = LLMPlayerConfig.defaults();
        Assert.assertEquals("dialog defaults must mirror LLMConfig: personality OFF",
                Boolean.FALSE, d.isPersonalityEnabled());
    }

    @Test
    public void personalityRemainsAvailableAsAnExplicitOptIn() {
        Assert.assertTrue("explicit personalityEnabled(true) must still work",
                new LLMConfig().personalityEnabled(true).isPersonalityEnabled());

        LLMPlayerConfig d = LLMPlayerConfig.defaults();
        d.setPersonalityEnabled(true);
        Assert.assertEquals(Boolean.TRUE, d.isPersonalityEnabled());
    }

    @Test
    public void nullSeatOverrideKeepsTheOffDefaultAndTrueOverrideEnablesIt() {
        TestLLMPlayer p = new TestLLMPlayer("PersonalityDefaultBot", RangeOfInfluence.ONE, 0);
        p.getLLMConfig()
                .apiEndpoint(OLLAMA_ENDPOINT)
                .model("deepseek-v4-flash:cloud");
        p.reconnect();

        Assert.assertFalse("a seat with no personality setting runs without a personality",
                p.getLLMConfig().isPersonalityEnabled());

        // Empty override config: every field null -> leave the server default alone.
        p.applyOverrides(new LLMPlayerConfig());
        Assert.assertFalse("null override must not flip personality on",
                p.getLLMConfig().isPersonalityEnabled());

        // Explicit per-seat opt-in.
        LLMPlayerConfig on = new LLMPlayerConfig();
        on.setPersonalityEnabled(true);
        p.applyOverrides(on);
        Assert.assertTrue("explicit per-seat personalityEnabled=true must enable it",
                p.getLLMConfig().isPersonalityEnabled());
    }
}
