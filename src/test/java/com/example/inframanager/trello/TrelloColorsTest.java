package com.example.inframanager.trello;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Claude: Палитры меток и обложек. Различаются они оттенками: {@code _light} и
 * {@code _dark} Trello принимает у метки, а у обложки молча игнорирует, — поэтому
 * обложку с оттенком надо отвергнуть при старте, а метку с ним — пропустить.
 */
class TrelloColorsTest {

    @Test
    void aLabelAcceptsEveryShadeOfEveryColour() {
        assertThat(TrelloColors.LABELS).hasSize(30).doesNotHaveDuplicates()
                .contains("black", "orange", "yellow_light", "yellow_dark");
        assertThat(TrelloColors.requireLabel(" Yellow_Dark ", "property")).isEqualTo("yellow_dark");
    }

    @Test
    void aCoverRejectsAShade() {
        assertThatThrownBy(() -> TrelloColors.requireCover("yellow_dark", "infra-manager.lifecycle.repos[].cover"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("infra-manager.lifecycle.repos[].cover")
                .hasMessageContaining("yellow_dark");
    }

    @Test
    void theBaseColoursComeFirstSoTheyAreHandedOutBeforeAnyShade() {
        assertThat(TrelloColors.LABELS.subList(0, TrelloColors.COVERS.size()))
                .containsExactlyElementsOf(TrelloColors.COVERS);
    }

    @Test
    void noColourMeansNoColour() {
        assertThat(TrelloColors.requireLabel(" ", "property")).isNull();
        assertThat(TrelloColors.requireCover(null, "property")).isNull();
    }
}
