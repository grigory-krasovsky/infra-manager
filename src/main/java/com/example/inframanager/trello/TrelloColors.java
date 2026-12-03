package com.example.inframanager.trello;

import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Claude: Палитры Trello — других цветов у него нет. У меток и обложек они разные:
 * метке доступны все 30 оттенков — 10 базовых цветов, у каждого приглушённый
 * ({@code _light}) и насыщенный ({@code _dark}) варианты, — а обложке только 10
 * базовых. В интерфейсе оттенки называются по-своему: «приглушённый жёлтый» — это
 * {@code yellow_light}, «коричневый» — {@code yellow_dark}.
 *
 * <p>Незнакомый цвет Trello принимает молча и не красит ничего, так что сверяться с этим
 * списком нужно при старте: иначе об опечатке узнаёшь по карточке, которая осталась
 * прежней, и гадаешь, дошёл ли до Trello запрос вообще.
 */
public final class TrelloColors {

    /** Claude: Цвета обложки карточки; оттенков {@code _light}/{@code _dark} она не принимает. */
    public static final List<String> COVERS = List.of(
            "green", "yellow", "orange", "red", "purple", "blue", "sky", "lime", "pink", "black");

    /**
     * Claude: Цвета метки. Порядок важен: из него берётся первый свободный цвет для
     * метки без настроенного, поэтому базовые цвета идут первыми — оттенки достаются,
     * только когда базовые на доске заняты.
     */
    public static final List<String> LABELS = Stream.of(
                    COVERS.stream(),
                    COVERS.stream().map(color -> color + "_light"),
                    COVERS.stream().map(color -> color + "_dark"))
            .flatMap(colors -> colors)
            .toList();

    private TrelloColors() {
    }

    /**
     * @param property имя настройки для сообщения об ошибке — без него непонятно, какую
     *                 строку конфигурации править
     * @return цвет в том виде, в каком его ждёт Trello, либо null, если значения нет
     * @throws IllegalArgumentException если такого цвета у обложки Trello не существует
     */
    public static String requireCover(String color, String property) {
        return requireIn(COVERS, color, property);
    }

    /**
     * Claude: То же для метки: проверяется по палитре из 30 оттенков.
     *
     * @throws IllegalArgumentException если такого цвета у метки Trello не существует
     */
    public static String requireLabel(String color, String property) {
        return requireIn(LABELS, color, property);
    }

    private static String requireIn(List<String> palette, String color, String property) {
        if (color == null || color.isBlank()) {
            return null;
        }
        String normalised = color.trim().toLowerCase(Locale.ROOT);
        if (!palette.contains(normalised)) {
            throw new IllegalArgumentException(
                    "%s: '%s' is not a Trello colour; allowed: %s".formatted(property, color, palette));
        }
        return normalised;
    }
}
