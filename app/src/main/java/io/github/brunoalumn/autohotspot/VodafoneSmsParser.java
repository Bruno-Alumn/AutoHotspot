// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads Vodafone ES Prepago renewal and data usage texts, in Spanish or English.
 * Pure Java, no Android dependencies.
 *
 * A wrong match silently corrupts the user's plan, so anything doubtful (roaming allowances,
 * offers, failed or upcoming renewals, "when you have used 100%...") is ignored.
 */
final class VodafoneSmsParser {
    static final int DEFAULT_CYCLE_DAYS = 28;

    enum EventType { NONE, RENEWED, REMAINING_GB, PERCENT_USED }

    static final class ParsedSms {
        static final ParsedSms NONE = new ParsedSms(EventType.NONE, Double.NaN, 0, 0);

        final EventType type;
        /** GB left, or the allowance of a renewal. NaN when the message gave none. */
        final double gbValue;
        /** Set for RENEWED only. */
        final int cycleDays;
        /** True when the renewal SMS explicitly named a cycle duration. */
        final boolean hasCycleDays;
        /** Set for PERCENT_USED only. */
        final int percentUsed;

        ParsedSms(EventType type, double gbValue, int cycleDays, int percentUsed) {
            this(type, gbValue, cycleDays, percentUsed, false);
        }

        ParsedSms(EventType type, double gbValue, int cycleDays, int percentUsed,
                  boolean hasCycleDays) {
            this.type = type;
            this.gbValue = gbValue;
            this.cycleDays = cycleDays;
            this.percentUsed = percentUsed;
            this.hasCycleDays = hasCycleDays;
        }

        boolean hasGb() {
            return !Double.isNaN(gbValue);
        }
    }

    // All patterns run on normalized text: lower case, no accents, single spaces.

    private static final Pattern SENDER_NAME =
            Pattern.compile("(?:info)?vodafone(?:es|info|prepago|yu)?");
    private static final Pattern SENDER_CODE = Pattern.compile("(?:\\+34)?(?:22123|22134|134)");

    /** Sentence ends only: the dot in "45.2" is not followed by a space. */
    private static final Pattern SENTENCE_END = Pattern.compile("[.!?;]+(?=\\s|$)");

    private static final String VOLUME = "(\\d+(?:[.,]\\d+)*)\\s*(gb|gigas?|mb|megas?)\\b";
    private static final Pattern ANY_VOLUME = Pattern.compile("(?<![\\d.,])" + VOLUME);
    private static final Pattern DAYS = Pattern.compile("\\b(\\d{1,3})\\s*(?:dias?|days?)\\b");
    private static final Pattern DURATION_DAYS = Pattern.compile(
            "\\b(?:durante|por|para(?: los proximos| las proximas)?|cada|for|every|proximos|valid[oa]? (?:por|durante))"
                    + "\\s+(\\d{1,3})\\s*(?:dias?|days?)\\b");
    private static final Pattern PAST_DAYS = Pattern.compile(
            "\\bhace\\s+\\d{1,3}\\s*(?:dias?|days?)\\b|\\b\\d{1,3}\\s*(?:dias?|days?)\\s+ago\\b");

    private static final Pattern RENEWED = Pattern.compile(
            "\\brenovado (?:automaticamente |correctamente )?(?:tu|la) (?:tarifa|cuota|plan)\\b"
                    + "|\\b(?:tarifa|cuota|plan)\\b.{0,40}?\\b(?:se ha|ha sido) "
                    + "(?:automaticamente |correctamente )?renovad[oa]\\b"
                    + "|\\b(?:plan|tariff|bundle|allowance)\\b.{0,40}?\\b(?:has been|was|has) "
                    + "(?:automatically |successfully )?renewed\\b");
    /** Also the imperative of "top up and renew your plan", hence {@link #NOT_YET}. */
    private static final Pattern RENEWS_NOW = Pattern.compile("\\brenueva (?:hoy )?tu (?:cuota|tarifa)\\b");
    private static final Pattern NOT_YET = Pattern.compile(
            "\\b(?:recarga\\w*|manana|proxim[oa]|antes|para|el dia|el \\d{1,2})\\b");
    private static final Pattern NOT_RENEWED = Pattern.compile(
            "\\bno (?:(?:se|te|ha|han|hemos|sido|podido) )*renueva\\b"
                    + "|\\bno (?:(?:se|te|ha|han|hemos|sido|podido) )*renovad[oa]\\b");

    private static final Pattern REMAINING_BEFORE = Pattern.compile(
            "\\b(?:quedan?|dispones de|remaining|restantes?|you have)\\b"
                    + "(?:(?!\\b(?:dias?|days?|used|consumed)\\b)\\D){0,30}?" + VOLUME);
    private static final Pattern REMAINING_AFTER = Pattern.compile(
            "(?<![\\d.,])" + VOLUME + "(?: (?:de|of|tus?|your|datos|data))*"
                    + " (?:remaining|left|restantes|disponibles)\\b");

    private static final Pattern PERCENT = Pattern.compile(
            "\\b(?:consumido|gastado|usado|utilizado|alcanzado|superado|used|consumed|reached)\\b"
                    + "[^\\d%]{0,30}(\\d{1,3})(?:[.,]\\d+)?\\s*%"
                    + "(?:(?!minut|sms|llamada|call).){0,40}?"
                    + "\\b(?:\\d*gb|gigas?|\\d*mb|megas?|datos|data|internet)\\b");

    private static final Pattern CONDITIONAL =
            Pattern.compile("\\b(?:cuando|si|una vez|when|once|if)\\b");
    private static final Pattern OTHER_ALLOWANCE = Pattern.compile(
            "\\b(?:roaming|itinerancia|ue|eu|extranjero|abroad)\\b");
    private static final Pattern PAST_USAGE = Pattern.compile(
            "\\b(?:consum\\w*|gastad\\w*|used|anterior|previous)\\b");
    private static final Pattern BONUS_NEXT = Pattern.compile(
            "\\s*(?:de |of )?(?:datos |data )?(?:extras?|gratis|adicional(?:es)?|regalo|free|bonus)\\b.*");

    private VodafoneSmsParser() {}

    static boolean isVodafoneSender(String address) {
        if (address == null) return false;
        String s = normalize(address).replaceAll("[\\s._-]", "");
        return SENDER_NAME.matcher(s).matches() || SENDER_CODE.matcher(s).matches();
    }

    /** Never null; type is NONE for other senders and for texts that say nothing usable. */
    static ParsedSms parse(String sender, String body) {
        if (body == null || !isVodafoneSender(sender)) return ParsedSms.NONE;
        String text = normalize(body);
        String[] sentences = SENTENCE_END.split(text);

        // A renewal resets everything, and an exact figure beats a rounded percentage.
        for (String s : sentences) {
            if (isRenewal(s)) {
                int explicitDays = findCycleDays(sentences);
                return new ParsedSms(EventType.RENEWED, allowance(sentences),
                        explicitDays > 0 ? explicitDays : DEFAULT_CYCLE_DAYS, 0, explicitDays > 0);
            }
        }
        for (String s : sentences) {
            double gb = remainingGb(s);
            if (!Double.isNaN(gb)) return new ParsedSms(EventType.REMAINING_GB, gb, 0, 0);
        }
        for (String s : sentences) {
            Matcher m = PERCENT.matcher(s);
            if (!m.find() || isConditional(s, m) || OTHER_ALLOWANCE.matcher(s).find()) continue;
            int percent = Integer.parseInt(m.group(1));
            if (percent <= 100) {
                return new ParsedSms(EventType.PERCENT_USED, Double.NaN, 0, percent);
            }
        }
        return ParsedSms.NONE;
    }

    private static boolean isRenewal(String s) {
        if (NOT_RENEWED.matcher(s).find()) return false;
        Matcher done = RENEWED.matcher(s);
        if (done.find()) return !isConditional(s, done);
        Matcher now = RENEWS_NOW.matcher(s);
        return now.find() && !isConditional(s, now) && !NOT_YET.matcher(s).find();
    }

    private static double allowance(String[] sentences) {
        for (String s : sentences) {
            if (OTHER_ALLOWANCE.matcher(s).find() || PAST_USAGE.matcher(s).find()) continue;
            Matcher m = ANY_VOLUME.matcher(s);
            while (m.find()) {
                double gb = toGb(m.group(1), m.group(2));
                if (gb > 0.0 && !isBonus(s, m.end(2))) return gb;
            }
        }
        return Double.NaN;
    }

    private static int findCycleDays(String[] sentences) {
        // First pass: prefer explicit cycle duration phrases in non-roaming/non-past sentences.
        for (String s : sentences) {
            if (OTHER_ALLOWANCE.matcher(s).find() || PAST_USAGE.matcher(s).find()) continue;
            Matcher m = DURATION_DAYS.matcher(s);
            while (m.find()) {
                int days = Integer.parseInt(m.group(1));
                if (days >= 1 && days <= 365) return days;
            }
        }
        // Second pass: any non-past-tense day count in non-roaming/non-past sentences.
        for (String s : sentences) {
            if (OTHER_ALLOWANCE.matcher(s).find() || PAST_USAGE.matcher(s).find()) continue;
            String cleaned = PAST_DAYS.matcher(s).replaceAll(" ");
            Matcher m = DAYS.matcher(cleaned);
            while (m.find()) {
                int days = Integer.parseInt(m.group(1));
                if (days >= 1 && days <= 365) return days;
            }
        }
        return 0;
    }

    private static double remainingGb(String s) {
        if (OTHER_ALLOWANCE.matcher(s).find()) return Double.NaN;
        for (Pattern p : new Pattern[] {REMAINING_BEFORE, REMAINING_AFTER}) {
            Matcher m = p.matcher(s);
            if (m.find() && !isConditional(s, m) && !isBonus(s, m.end(2))) {
                return toGb(m.group(1), m.group(2));
            }
        }
        return Double.NaN;
    }

    private static boolean isConditional(String s, Matcher match) {
        return CONDITIONAL.matcher(s.substring(0, match.start())).find();
    }

    private static boolean isBonus(String s, int volumeEnd) {
        return BONUS_NEXT.matcher(s.substring(volumeEnd)).matches();
    }

    private static double toGb(String number, String unit) {
        boolean mb = unit.startsWith("m");
        int decimal = Math.max(number.lastIndexOf('.'), number.lastIndexOf(','));
        if (decimal >= 0) {
            char separator = number.charAt(decimal);
            boolean repeated = number.indexOf(separator) != decimal;
            boolean mixed = number.indexOf(separator == '.' ? ',' : '.') >= 0;
            // "1.024 MB" is a thousands separator: nobody quotes thousandths of a megabyte.
            boolean thousands = repeated
                    || (mb && !mixed && number.length() - decimal - 1 == 3);
            String whole = number.substring(0, decimal).replaceAll("[.,]", "");
            number = whole + (thousands ? "" : ".") + number.substring(decimal + 1);
        }
        double value = Double.parseDouble(number);
        return mb ? value / 1024.0 : value;
    }

    private static String normalize(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\u00A0\\u202F]+", " ")
                .trim();
    }
}
