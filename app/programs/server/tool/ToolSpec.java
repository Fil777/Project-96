package server.tool;

/// Спецификация однотипного инструмента: имя, имя поля запроса, область
/// данных и все тексты, которые раньше были размазаны по toolsList.
public record ToolSpec(String name, String field, String area,
                String description, String fieldDescription, String missing) {}
