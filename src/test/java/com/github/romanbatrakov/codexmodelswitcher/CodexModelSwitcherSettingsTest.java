package com.github.romanbatrakov.codexmodelswitcher;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

class CodexModelSwitcherSettingsTest {

    /**
     * Default presets must point at models Codex still lists: IntelliJ does not
     * store unchanged defaults, so every user who kept them switches to these.
     */
    @Test
    void defaultPresetsUseKnownModels() {
        CodexModelSwitcherSettings.Data defaults = new CodexModelSwitcherSettings.Data();
        Set<String> shortcuts = new HashSet<>();
        for (ModelPreset.PresetId presetId : ModelPreset.PresetId.values()) {
            String model = defaults.model(presetId);
            assertTrue(ModelPreset.knownModels().contains(model), presetId + " default model " + model);
            assertTrue(ModelPreset.effortOptionsFor(model).contains(defaults.effort(presetId)),
                    presetId + " default effort " + defaults.effort(presetId));
            assertTrue(shortcuts.add(defaults.shortcut(presetId)), presetId + " default shortcut is unique");
        }
    }
}
