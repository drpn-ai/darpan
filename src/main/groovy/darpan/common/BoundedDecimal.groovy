package darpan.common

/**
 * DAR-OPS-029 (OC219, OC242, security). A number from a record, written as text without expanding it. A decimal's plain
 * text spells its digits out, so 1E999999999 is a billion characters, and stripping 100E2147483647's trailing zeros
 * overflows its int scale (ArithmeticException). Every place that reads, writes or scales a record's or a tenant's number
 * goes through here. A leaf: it imports nothing, so core, judge, audit, conclusions and the connectors share it.
 */
class BoundedDecimal {

    /** Digits a number may have either side of the point to be written or scaled: past 2^53 a double has no exact digits. */
    static final int MAX_DIGITS = 16

    /** Characters a number's text may have to be read at all (OC242): a multi-MB digit string is never parsed or stripped. */
    static final int MAX_TEXT = 100

    /** The same cap on a number that arrives already parsed (a JSON reader's BigDecimal): 10^100 needs 333 bits. */
    private static final int MAX_BITS = 333

    /**
     * raw as a BigDecimal, trailing zeros stripped, when it is a number of at most MAX_DIGITS digits either side of the point;
     * null otherwise (not a number, NaN or Infinity, text past MAX_TEXT, an exponent too large to strip or to write).
     */
    static BigDecimal of(Object raw) {
        return bounded(read(raw))
    }

    /**
     * raw as written (its scale kept, so 96.90 stays 96.90 and 140 stays 140) under the same bound as of(); a value written
     * with more than MAX_DIGITS places either side (1.000000000000000000000, 0E-999999999) comes back as its plain value,
     * since arithmetic on a scale as written that wide expands it. Null when of() is.
     */
    static BigDecimal exact(Object raw) {
        BigDecimal value = read(raw)
        BigDecimal stripped = bounded(value)
        if (stripped == null) return null
        return Math.abs((long) value.scale()) <= MAX_DIGITS ? value : new BigDecimal(stripped.toPlainString())
    }

    /** raw's plain text when bounded (integral as a whole number, otherwise its shortest exact decimal); else raw's own text. */
    static String plainText(Object raw) {
        BigDecimal value = of(raw)
        return value != null ? value.toPlainString() : raw?.toString()
    }

    /** raw parsed when its size allows it to be (MAX_TEXT, MAX_BITS); null for anything else, NaN and Infinity included. */
    private static BigDecimal read(Object raw) {
        if (raw == null) return null
        if (raw instanceof BigDecimal) return ((BigDecimal) raw).unscaledValue().bitLength() > MAX_BITS ? null : (BigDecimal) raw
        if (raw instanceof BigInteger) return ((BigInteger) raw).bitLength() > MAX_BITS ? null : new BigDecimal((BigInteger) raw)
        String text = raw.toString().trim()
        if (text.length() > MAX_TEXT) return null
        try {
            return new BigDecimal(text)
        } catch (NumberFormatException ignored) {
            return null
        }
    }

    private static BigDecimal bounded(BigDecimal value) {
        if (value == null) return null
        BigDecimal stripped
        try {
            stripped = value.stripTrailingZeros()
        } catch (ArithmeticException ignored) {
            return null
        }
        long integerDigits = (long) stripped.precision() - (long) stripped.scale()
        return integerDigits > MAX_DIGITS || stripped.scale() > MAX_DIGITS || stripped.scale() < -MAX_DIGITS ? null : stripped
    }
}
