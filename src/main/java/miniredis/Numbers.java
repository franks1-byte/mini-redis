package miniredis;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;

/** Number parsing and printing that follows Redis, which is stricter than Java. */
public final class Numbers {
    private Numbers() {
    }

    /** Accepts only the canonical form: no plus sign, no spaces, no leading zeros. */
    static Long toLong(byte[] data) {
        if (data.length == 0 || data.length > 20) {
            return null;
        }
        String text = new String(data, StandardCharsets.ISO_8859_1);
        try {
            long value = Long.parseLong(text);
            return Long.toString(value).equals(text) ? value : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static Double toDouble(byte[] data) {
        String text = new String(data, StandardCharsets.ISO_8859_1).toLowerCase();
        switch (text) {
            case "inf", "+inf", "infinity", "+infinity":
                return Double.POSITIVE_INFINITY;
            case "-inf", "-infinity":
                return Double.NEGATIVE_INFINITY;
            default:
        }
        // Double.parseDouble also takes " 1", "1d" and "NaN". Redis does not.
        if (!text.matches("[+-]?(\\d+\\.?\\d*|\\.\\d+)(e[+-]?\\d+)?")) {
            return null;
        }
        return Double.parseDouble(text);
    }

    /** Shortest text that reads back as the same double, without a trailing ".0". */
    public static String format(double value) {
        if (Double.isInfinite(value)) {
            return value > 0 ? "inf" : "-inf";
        }
        if (value == Math.rint(value) && Math.abs(value) < 1e17) {
            return Long.toString((long) value);
        }
        BigDecimal exact = new BigDecimal(Double.toString(value)).stripTrailingZeros();
        int exponent = exact.precision() - exact.scale() - 1;
        if (exponent >= -7 && exponent < 21) {
            return exact.toPlainString();
        }
        String digits = exact.unscaledValue().abs().toString();
        String mantissa = digits.length() == 1 ? digits : digits.charAt(0) + "." + digits.substring(1);
        return (value < 0 ? "-" : "") + mantissa + "e" + (exponent < 0 ? "-" : "+") + Math.abs(exponent);
    }
}
