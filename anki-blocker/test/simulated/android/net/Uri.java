package android.net;
public record Uri(String value) { public static Uri parse(String text) {return new Uri(text);} }
