package server.data;

/// Запись в базе данных школы: код — {название, текст}.
public record ServerRecord(String title, String text) {}
