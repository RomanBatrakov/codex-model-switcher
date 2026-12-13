package com.github.romanbatrakov.codexmodelswitcher;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelPresetTest {

    @Test
    void testValidateModel() {
        assertNull(ModelPreset.validateModel("gpt-6.1-terra"));
        assertNull(ModelPreset.validateModel("gpt-4o_v1"));
        assertTrue(ModelPreset.isValidModel("gpt-6.1-terra"));

        assertFalse(ModelPreset.isValidModel(null));
        assertFalse(ModelPreset.isValidModel(""));
        assertFalse(ModelPreset.isValidModel("model with spaces"));
        assertFalse(ModelPreset.isValidModel("model;injection"));
    }

    @Test
    void testValidateEffortForUnknownModelAllowsEverything() {
        for (String effort : ModelPreset.EFFORT_OPTIONS) {
            assertNull(ModelPreset.validateEffort("some-custom-openrouter-model", effort));
        }
        assertTrue(ModelPreset.isValidEffort("some-custom-openrouter-model", "MEDIUM"));
        assertFalse(ModelPreset.isValidEffort("some-custom-openrouter-model", "extreme"));
        assertFalse(ModelPreset.isValidEffort("some-custom-openrouter-model", null));
    }

    @Test
    void testValidateEffortRestrictedPerKnownModel() {
        // Astra, Sol and Terra support the full range, including "ultra".
        assertNull(ModelPreset.validateEffort("gpt-6-astra", "ultra"));
        assertNull(ModelPreset.validateEffort("gpt-6.3-astra", "ultra"));
        assertNull(ModelPreset.validateEffort("gpt-6.2-sol", "ultra"));
        assertNull(ModelPreset.validateEffort("gpt-6.2-astra", "ultra"));
        assertNull(ModelPreset.validateEffort("gpt-6.1-terra", "ultra"));
        assertNull(ModelPreset.validateEffort("gpt-6.1-sol", "ultra"));
        assertNull(ModelPreset.validateEffort("gpt-6-sol", "ultra"));

        // Luna (both generations) supports up to "max", but not "ultra".
        assertNull(ModelPreset.validateEffort("gpt-6-luna", "max"));
        assertFalse(ModelPreset.isValidEffort("gpt-6-luna", "ultra"));
        assertNull(ModelPreset.validateEffort("gpt-5.6-luna", "max"));
        assertFalse(ModelPreset.isValidEffort("gpt-5.6-luna", "ultra"));
    }

    @Test
    void testEffortOptionsFor() {
        assertEquals(
                List.of("low", "medium", "high", "xhigh", "max", "ultra"),
                ModelPreset.effortOptionsFor("gpt-6-astra"));
        assertEquals(
                List.of("low", "medium", "high", "xhigh", "max", "ultra"),
                ModelPreset.effortOptionsFor("gpt-6-sol"));
        assertEquals(
                List.of("low", "medium", "high", "xhigh", "max"),
                ModelPreset.effortOptionsFor("gpt-6-luna"));
        assertEquals(
                List.of("low", "medium", "high", "xhigh", "max"),
                ModelPreset.effortOptionsFor("gpt-5.6-luna"));
        assertEquals(ModelPreset.EFFORT_OPTIONS, ModelPreset.effortOptionsFor("unknown-model"));
        assertEquals(ModelPreset.EFFORT_OPTIONS, ModelPreset.effortOptionsFor(null));
    }

    @Test
    void testRequireModelAndEffort() {
        assertEquals("gpt-6.2-sol", ModelPreset.requireModel(" gpt-6.2-sol "));
        assertEquals("xhigh", ModelPreset.requireEffort("gpt-6.2-sol", " XHIGH "));

        assertThrows(IllegalArgumentException.class, () -> ModelPreset.requireModel("bad model!"));
        assertThrows(IllegalArgumentException.class,
                () -> ModelPreset.requireEffort("gpt-6.2-sol", "invalid_effort"));
        assertThrows(IllegalArgumentException.class,
                () -> ModelPreset.requireEffort("gpt-6-luna", "ultra"));
    }

    @Test
    void testPersistentOnlyWhereCodexOffersIt() {
        // Codex offers "persistent" for gpt-6.3-astra, between xhigh and max.
        assertEquals(List.of("low", "medium", "high", "xhigh", "persistent", "max", "ultra"),
                ModelPreset.effortOptionsFor("gpt-6.3-astra"));
        assertEquals("persistent", ModelPreset.requireEffort("gpt-6.3-astra", " Persistent "));
        assertFalse(ModelPreset.isValidEffort("gpt-6.2-astra", "persistent"));
        assertFalse(ModelPreset.isValidEffort("gpt-6-luna", "persistent"));
        // An unknown model may be anything, so every level stays allowed.
        assertTrue(ModelPreset.isValidEffort("some-custom-openrouter-model", "persistent"));
    }

    @Test
    void testKnownModelsListNewestFirst() {
        // This order is the order of the model suggestions in Settings.
        assertEquals(List.of("gpt-6.3-astra", "gpt-6.2-sol", "gpt-6.2-astra"),
                ModelPreset.knownModels().subList(0, 3));
        assertEquals(List.of("low", "medium", "high", "xhigh", "max", "ultra"),
                ModelPreset.effortOptionsFor("gpt-6.2-astra"));
        // Dropped from Codex's own model list.
        assertFalse(ModelPreset.knownModels().contains("gpt-5.6-terra"));
        assertFalse(ModelPreset.knownModels().contains("gpt-5.6-sol"));
    }
}
