package shared;

import java.util.Arrays;
import java.util.stream.IntStream;

/// Шифрование перестановкой: char ↔ int, с использованием Stream API.
public class Crypt {
    private final int columns;

    public Crypt(int columns) {
        this.columns = columns;
    }

    public int charToInt(char ch) {
        return ((ch - 32) / this.columns) * 100
                + this.columns - ((ch - 32) % this.columns);
    }

    public int[] charToInt(char[] ch) {
        return IntStream.range(0, ch.length).map(i -> charToInt(ch[i])).toArray();
    }

    public int[] stringToInt(String str) {
        return charToInt(str.toCharArray());
    }

    public char intToChar(int k) {
        return (char) ((k / 100) * this.columns
                + (this.columns - (k % 100)) + 32);
    }

    public char[] intToChar(int[] k) {
        char[] result = new char[k.length];
        IntStream.range(0, k.length).forEach(i -> result[i] = intToChar(k[i]));
        return result;
    }

    public String intToString(int[] k) {
        return new String(intToChar(k));
    }
}
