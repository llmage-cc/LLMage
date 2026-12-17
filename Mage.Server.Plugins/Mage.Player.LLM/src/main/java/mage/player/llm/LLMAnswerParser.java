package mage.player.llm;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure, side-effect-free answer parsers for the LLM player.
 *
 * <p>Both parsers were extracted out of {@link LLMPlayer} because the two
 * filed defects in them were only reachable through a live game: the answer
 * parsers are the part that has to be exercisable without a game harness.
 * Nothing in here logs and nothing throws — the caller owns every diagnostic
 * (it has the raw answer and the logger) and every recovery decision.
 *
 * <p>Defect 1 (target selection): the validator accepts any run of digits,
 * commas and whitespace, but the old parse arms split on comma only, so a
 * whitespace-separated answer ({@code "18   2       19  18"}) arrived as one
 * token and the resulting {@code NumberFormatException} was re-thrown as a
 * {@code RuntimeException} that ended the game as a technical winner.
 *
 * <p>Defect 2 (sideboard): the old line parser returned each answer line
 * verbatim, so markdown emphasis, bullet markers and stray section labels all
 * became card names and every such token failed to resolve.
 *
 * <p>Multi-card sideboard lines: an answer that puts several cards on ONE line
 * ({@code "IN: 2x Massacre 3x Duress Haywire Mite"}) used to
 * be one entry, so only its first card could ever resolve and the rest were
 * lost. The parser now splits such a line on the names that are LEGAL FOR THE
 * DECK BEING EDITED, longest name first, keeping each {@code Nx} count — see
 * {@link #parseCardList(String, Collection)}. The prompt still asks for one
 * card per line and nothing else about the sideboard step changes; a line that
 * does not match the deck's names end to end is left exactly as it was, so the
 * caller's correction flow still owns it.
 */
public final class LLMAnswerParser {

    private LLMAnswerParser() {
    }

    // ==================================================================
    //  TARGET SELECTION NUMBERS
    // ==================================================================

    /**
     * Numbers parsed out of a target-selection answer, plus the tokens that
     * could not be parsed. Skipped tokens exist so the caller can warn about
     * them with the raw answer in hand; the parser only ever skips.
     */
    public static final class TargetNumbers {
        private final List<Integer> numbers;
        private final List<String> skipped;

        TargetNumbers(List<Integer> numbers, List<String> skipped) {
            this.numbers = Collections.unmodifiableList(numbers);
            this.skipped = Collections.unmodifiableList(skipped);
        }

        /** Parsed selection numbers in answer order (may contain 0 = cancel). */
        public List<Integer> numbers() {
            return numbers;
        }

        /**
         * Tokens that looked numeric but could not be parsed — in practice a
         * digit run too large for an {@code int}. Never throws over these.
         */
        public List<String> skipped() {
            return skipped;
        }
    }

    /**
     * Parse the selection numbers out of an answer. Splits on one or more
     * commas OR whitespace — exactly the accept-set the target validator
     * allows ({@code [\d,\s]+}) — so whitespace-separated production answers
     * such as {@code "18   2       19  18"} parse instead of blowing up.
     *
     * <p>Only the first line is read (reasoning blocks contain numbers that
     * are not selections), and every non-digit, non-comma, non-whitespace
     * character is stripped first, so a prose answer still contributes its
     * digits ({@code "pick 2 then 5 ok"} → {@code [2, 5]}).
     *
     * @return parsed numbers in answer order; empty when the answer carries
     *         none. Never null, never throws.
     */
    public static List<Integer> parseTargetNumbers(String answer) {
        return parseTargetNumbersReporting(answer).numbers();
    }

    /**
     * Same parse as {@link #parseTargetNumbers(String)}, also reporting the
     * tokens that could not be parsed so the caller can log them. A bad token
     * is skipped, never fatal: the caller's retry ladder (fewer than
     * {@code min} targets) stays the only recovery path.
     */
    public static TargetNumbers parseTargetNumbersReporting(String answer) {
        List<Integer> numbers = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        if (answer == null) {
            return new TargetNumbers(numbers, skipped);
        }
        String firstLine = answer.split("\n", 2)[0];
        String cleaned = firstLine.replaceAll("[^0-9,\\s]", "");
        for (String token : cleaned.split("[,\\s]+")) {
            if (token.isEmpty()) continue;
            try {
                numbers.add(Integer.parseInt(token));
            } catch (NumberFormatException e) {
                // Numeric-looking but unparseable (an int overflow from a digit
                // run such as a timestamp). Skip it — a throw here is what used
                // to end the game as a technical winner.
                skipped.add(token);
            }
        }
        return new TargetNumbers(numbers, skipped);
    }

    // ==================================================================
    //  SIDEBOARD CARD LISTS
    // ==================================================================

    /** A line that is nothing but a section label carries no card name. */
    private static final Pattern SECTION_LABEL_ONLY =
            Pattern.compile("(?i)^(?:IN|OUT|SIDEBOARD|PLAN)\\s*:?$");

    /** A section label prefixed to an inline list ("IN: Pyroblast, REB"). */
    private static final Pattern SECTION_LABEL_PREFIX =
            Pattern.compile("(?i)^(?:IN|OUT|SIDEBOARD|PLAN)\\s*:\\s*");

    /** Leading markdown list marker: "- ", "+ ", a bullet char, or "1."/"1)". */
    private static final Pattern LIST_MARKER =
            Pattern.compile("^(?:[-+\\u2022\\u00b7\\u2023\\u25aa\\u25cf\\u25e6]|\\d+[.)])\\s*");

    /**
     * Parse a sideboard section (the text after {@code IN:} or {@code OUT:})
     * into card-name entries, one per answer line.
     *
     * <p>Each line is normalised before it can become a card name: markdown
     * emphasis is stripped ({@code **}, {@code __}, {@code *}, backtick,
     * {@code ~~}), a leading list marker is stripped ({@code -}, {@code +},
     * bullet chars, {@code 1.}/{@code 1)}), and the line is trimmed. Lines
     * that end up empty, that are {@code NONE}, or that are a residual section
     * label ({@code IN:}, {@code OUT:}, {@code SIDEBOARD}, {@code PLAN}) are
     * dropped. A label prefixed to real content ({@code "IN: Pyroblast"}) is
     * stripped so the card name behind it survives.
     *
     * <p>Commas are deliberately NOT split here: card names legitimately
     * contain them ("Kess, Dissident Mage", "Atraxa, Praetors' Voice"). The
     * caller resolves the whole line first and only falls back to the
     * comma-split parts — see {@link #cardNameCandidates(String)}.
     *
     * @return normalised entries in answer order; empty when nothing is left.
     *         Never null, never throws. A line holding several cards is NOT
     *         split here — the parser has no deck context; pass the deck's names
     *         to {@link #parseCardList(String, Collection)} for that.
     */
    public static List<String> parseCardList(String section) {
        return parseCardList(section, null);
    }

    /**
     * Parse a sideboard section into card names, splitting a line that holds
     * several cards on the names that are legal for the deck being edited.
     *
     * <p>The multi-card sideboard contract: the prompt still asks for one card
     * per line, but a model that answers
     * {@code "IN: 2x Massacre 3x Duress Haywire Mite"} must still produce three
     * entries with their counts instead of one unresolvable token. Each line is
     * matched left to right against {@code deckLegalNames}, taking the LONGEST
     * legal name at each position; a piece that no legal name matches makes the
     * whole line fall back to today's single entry, so nothing is guessed and a
     * card outside the deck can never be produced.
     *
     * @param deckLegalNames every name legal for the deck being edited (its
     *        maindeck and sideboard); null or empty keeps the legacy
     *        one-entry-per-line behaviour, because the parser cannot know the
     *        match set on its own.
     * @return card names in answer order, each repeated per copy; empty when
     *         nothing is left. Never null, never throws.
     */
    public static List<String> parseCardList(String section, Collection<String> deckLegalNames) {
        List<String> names = new ArrayList<>();
        for (CardListEntry entry : parseCardListEntries(section, deckLegalNames)) {
            for (int i = 0; i < entry.copies(); i++) {
                names.add(entry.name());
            }
        }
        return names;
    }

    /**
     * One sideboard section entry: the card name plus the number of copies the
     * answer asked for. A leading {@code Nx}/{@code N×} quantity prefix is
     * stripped BEFORE resolution and retained here as the edit count
     * ("2x Massacre" = two Massacre copies), never left on the name — the old
     * normaliser kept the prefix, so {@code findCardByName} resolved nothing and
     * the whole entry was reported unresolved (one seat's answer left 3
     * tokens unresolved and the deck was rejected as 59/16). The one exception
     * is a count below one: it is not a
     * count, so the prefix is left on the name and the entry stays unresolved,
     * exactly like an unknown card.
     */
    public static final class CardListEntry {
        private final String name;
        private final int copies;

        CardListEntry(String name, int copies) {
            this.name = name;
            this.copies = copies;
        }

        /** Normalised card name, quantity prefix removed. */
        public String name() {
            return name;
        }

        /** Number of copies the entry asked for (>= 1). */
        public int copies() {
            return copies;
        }

        @Override
        public String toString() {
            return copies + "x " + name;
        }
    }

    /** "2x Massacre" / "3× Duress" — a leading quantity prefix. */
    private static final Pattern QUANTITY_PREFIX =
            Pattern.compile("^(\\d{1,3})\\s*[xX\\u00d7]\\s+(.+)$");

    /**
     * Parse a sideboard section into (name, copies) entries. Same normalisation
     * as {@link #parseCardList(String)}, plus the leading {@code Nx}/{@code N×}
     * quantity prefix: stripped from the name and kept as the copy count. A
     * count below one is not stripped: the line stays whole so the entry is
     * unresolved, exactly like an unknown card.
     * Multi-card lines are not split here; see
     * {@link #parseCardListEntries(String, Collection)}.
     */
    public static List<CardListEntry> parseCardListEntries(String section) {
        return parseCardListEntries(section, null);
    }

    /**
     * Parse a sideboard section into (name, copies) entries, splitting every
     * line that holds several cards on the names legal for the deck being
     * edited.
     *
     * <p>Each line is normalised and its leading {@code Nx} count taken first
     * (both as before). The rest is then split on {@code deckLegalNames} by
     * {@link #splitLineOnDeckLegalNames}: longest legal name first at each
     * position, an {@code Nx} count in front of a piece belonging to that piece.
     * A line that cannot be matched end to end yields the SAME single entry it
     * yields without deck names — unresolved, for the caller's correction flow.
     *
     * @param deckLegalNames every name legal for the deck being edited (its
     *        maindeck and sideboard); null or empty keeps the legacy
     *        one-entry-per-line behaviour.
     */
    public static List<CardListEntry> parseCardListEntries(String section,
            Collection<String> deckLegalNames) {
        List<CardListEntry> entries = new ArrayList<>();
        if (section == null) return entries;
        boolean split = deckLegalNames != null && !deckLegalNames.isEmpty();
        for (String raw : section.split("[\\r\\n]+")) {
            String line = normaliseCardLine(raw);
            if (line == null) continue;
            int copies = 1;
            Matcher quantity = QUANTITY_PREFIX.matcher(line);
            if (quantity.matches()) {
                int count = Integer.parseInt(quantity.group(1));
                if (count >= 1) {
                    copies = count;
                    line = quantity.group(2).trim();
                }
                // A count below one is not a count. Keep the prefixed line
                // whole ("0x Duress") so the entry cannot resolve, exactly
                // like an unknown card — never silently move one copy the
                // answer did not ask for. The caller's correction flow owns it.
            }
            if (line.isEmpty()) continue;
            if (split) {
                List<CardListEntry> pieces = splitLineOnDeckLegalNames(line, copies, deckLegalNames);
                if (pieces != null) {
                    entries.addAll(pieces);
                    continue;
                }
            }
            entries.add(new CardListEntry(line, copies));
        }
        return entries;
    }

    /** An {@code Nx}/{@code N×} quantity in front of a card INSIDE a multi-card line. */
    private static final Pattern INLINE_QUANTITY =
            Pattern.compile("(\\d{1,3})\\s*[xX\\u00d7]\\s+");

    /**
     * Split one normalised answer line into entries on the names legal for the
     * deck: scan left to right, take the LONGEST legal name at each position
     * (case-insensitive), and keep the {@code Nx} count in front of each piece.
     *
     * <p>The whole line is one entry when it cannot be matched COMPLETELY — an
     * unknown piece, a near-miss, or a name that is only a prefix of a longer
     * word. Returning null makes the caller keep today's single entry, so the
     * line stays unresolved exactly as before. Only {@code deckLegalNames} can
     * ever match, so the split cannot invent a card or pick one outside the deck.
     *
     * @return the pieces in answer order, or null when the line does not match
     *         the deck's names end to end. Never empty.
     */
    private static List<CardListEntry> splitLineOnDeckLegalNames(String line, int firstCopies,
            Collection<String> deckLegalNames) {
        List<String> names = new ArrayList<>();
        for (String raw : deckLegalNames) {
            if (raw == null) continue;
            String name = collapseWhitespace(raw);
            if (!name.isEmpty()) names.add(name);
        }
        if (names.isEmpty()) return null;
        // Longest name first: at a position where "Wasteland" and "Wasteland
        // Strangler" both start the remaining text, the longer card must win.
        Collections.sort(names, new Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                int byLength = Integer.compare(b.length(), a.length());
                return byLength != 0 ? byLength : a.compareTo(b);
            }
        });
        String text = collapseWhitespace(line);
        List<CardListEntry> pieces = new ArrayList<>();
        int pos = 0;
        while (pos < text.length()) {
            int copies = pieces.isEmpty() ? firstCopies : 1;
            Matcher inline = INLINE_QUANTITY.matcher(text);
            if (inline.find(pos) && inline.start() == pos) {
                int count = Integer.parseInt(inline.group(1));
                if (count < 1) {
                    // A count below one is not a count: the line cannot be
                    // split, so the caller keeps it as ONE unresolved entry —
                    // never silently one copy. Same rule as the line prefix.
                    return null;
                }
                copies = count;
                pos = inline.end();
            }
            String matched = null;
            for (String name : names) {
                if (text.regionMatches(true, pos, name, 0, name.length())
                        && endsAtCardBoundary(text, pos + name.length())) {
                    matched = name;
                    break;
                }
            }
            if (matched == null) return null;
            pieces.add(new CardListEntry(text.substring(pos, pos + matched.length()), copies));
            pos += matched.length();
            while (pos < text.length() && isPieceBoundary(text.charAt(pos))) pos++;
        }
        return pieces.isEmpty() ? null : pieces;
    }

    /** A piece ends only at the end of the line, at whitespace, or at a comma. */
    private static boolean endsAtCardBoundary(String text, int end) {
        return end == text.length() || isPieceBoundary(text.charAt(end));
    }

    private static boolean isPieceBoundary(char c) {
        return Character.isWhitespace(c) || c == ',';
    }

    /** Trim and collapse whitespace runs so a doubled space cannot stop a match. */
    private static String collapseWhitespace(String s) {
        return s.trim().replaceAll("\\s+", " ");
    }

    /**
     * A trailer line the model appends after the card list: a line whose first
     * words are a reasoning/explanation label, optionally wrapped in markdown
     * emphasis ({@code "Reasoning: …"}, {@code "**Reasoning:** …"},
     * {@code "__Note__: …"}), with an optional list marker in front.
     *
     * <p>No Magic card name begins with these labels, so the cut can never eat a
     * real entry; only a prose paragraph is dropped.
     */
    private static final Pattern TRAILER_LINE = Pattern.compile(
            "(?i)^\\s*(?:[-+\\u2022\\u00b7]|\\d+[.)])?\\s*(?:[*_~`]+\\s*)*"
            + "(?:reasoning|explanation|notes?)(?:\\s*[*_~`]+)*\\s*:");

    /**
     * Cut a card-list section at the first trailer line — a line that begins
     * (after optional markdown emphasis and whitespace) with {@code "Reasoning:"},
     * {@code "Explanation:"}, {@code "Note:"} or {@code "Notes:"},
     * case-insensitive.
     *
     * <p>The OUT section runs to the end of the answer, so an explanation written
     * after the OUT list would otherwise become one card name and be reported as
     * an unresolved sideboard token. The cut is line-based and happens BEFORE
     * {@link #parseCardList(String)}, so card-name handling is untouched: names
     * carrying commas and apostrophes are still parsed whole and resolved by the
     * caller.
     *
     * @return the section up to (excluding) the first trailer line, or the whole
     *         section when it has none. Never null for a non-null input, never
     *         throws.
     */
    public static String cutAtTrailer(String section) {
        if (section == null) return null;
        StringBuilder kept = new StringBuilder(section.length());
        for (String line : section.split("[\\r\\n]+", -1)) {
            if (TRAILER_LINE.matcher(line).find()) break;
            kept.append(line).append('\n');
        }
        return kept.toString();
    }

    /**
     * Candidate name forms for one card-list entry, in resolution order: the
     * whole normalised entry first, then its comma-split parts (trimmed, empty
     * parts dropped). Card names containing commas therefore resolve as a
     * whole and are never blind-split; only an entry that does not resolve
     * whole (an inline {@code "Pyroblast, Red Elemental Blast"} answer) falls
     * back to its parts.
     */
    public static List<String> cardNameCandidates(String entry) {
        List<String> candidates = new ArrayList<>();
        if (entry == null) return candidates;
        String whole = entry.trim();
        if (whole.isEmpty()) return candidates;
        candidates.add(whole);
        if (whole.indexOf(',') >= 0) {
            for (String part : whole.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) candidates.add(trimmed);
            }
        }
        return candidates;
    }

    /** Normalise one answer line; null means "not a card name, drop it". */
    private static String normaliseCardLine(String raw) {
        if (raw == null) return null;
        String line = raw
                .replace("**", "")
                .replace("__", "")
                .replace("~~", "")
                .replace("`", "")
                .replace("*", "");
        line = LIST_MARKER.matcher(line.trim()).replaceFirst("").trim();
        if (SECTION_LABEL_ONLY.matcher(line).matches()) return null;
        line = SECTION_LABEL_PREFIX.matcher(line).replaceFirst("").trim();
        if (line.isEmpty()) return null;
        if (line.equalsIgnoreCase("NONE")) return null;
        return line;
    }

    // ==================================================================
    //  ACTION LISTS AND REASONING-CHANNEL RECOVERY
    // ==================================================================

    /**
     * Header of the priority action list rendered by
     * {@code LLMGameSerializer} (SECTION 4). The list is the numbered block
     * directly below it: {@code 0. Pass priority …}, then one entry per legal
     * action, then the skip entries.
     */
    private static final String ACTION_LIST_HEADER = "=== AVAILABLE ACTIONS ===";

    /** One numbered action-list entry: {@code "<id>. <description>"}. */
    private static final Pattern ACTION_ENTRY = Pattern.compile("^\\s*(\\d+)\\.\\s+(\\S.*)$");

    /**
     * A reasoning line that is nothing but the chosen id ({@code "3"},
     * {@code "**3**"}, {@code "3."}).
     */
    private static final Pattern ID_ONLY_LINE = Pattern.compile("^(\\d{1,3})$");

    /**
     * A reasoning line that is a labelled decision and nothing else
     * ({@code "Answer: 3"}, {@code "Action: 3"}, {@code "final: 3"}).
     */
    private static final Pattern LABELLED_ID_LINE = Pattern.compile(
            "(?i)^(?:final\\s+|my\\s+|chosen\\s+)*(?:final|answer|decision|action|choice|move|action\\s+number)"
            + "\\s*(?:is|=|:|#|-)?\\s*(\\d{1,3})$");

    /**
     * Explicit selection statements anywhere in the reasoning. Each pattern
     * captures the id in group 1. A statement must NAME the decision (label or
     * selection verb) — a bare id mentioned in prose is never a selection, which
     * is what keeps "action 3 is tempting, but …" from being read as a choice.
     * Deliberately absent: a bare {@code "action N"} phrase and the verb "take"
     * (a live blob read as a decision said "I'll take 4 → 1", i.e. 4 DAMAGE).
     */
    private static final List<Pattern> SELECTION_STATEMENTS = Collections.unmodifiableList(Arrays.asList(
            // "answer: 3", "decision = 3", "action number 3", "chosen action: 3", "final: 3"
            Pattern.compile("(?i)\\b(?:answer|decision|final|action\\s+number|chosen\\s+action)"
                    + "\\s*(?:is|=|:|#|-)\\s*(\\d{1,3})\\b"),
            // "the best action is 3", "the correct choice would be 3"
            Pattern.compile("(?i)\\b(?:best|correct|right|optimal)\\s+(?:action|choice|move)"
                    + "\\s*(?:is|would\\s+be|=|:)?\\s*(\\d{1,3})\\b"),
            // "I choose 3", "I'll pick action 3", "I would select 3"
            Pattern.compile("(?i)\\b(?:i(?:'ll|\\s+will|\\s+would|\\s+should)?\\s+(?:choose|pick|select)"
                    + "|i'm\\s+choosing|i\\s+am\\s+choosing)\\s+(?:action\\s+)?(\\d{1,3})\\b"),
            // "going with action 3", "choosing 3", "selecting 3", "picking 3"
            Pattern.compile("(?i)\\b(?:go(?:ing)?\\s+with|choosing|selecting|picking)"
                    + "\\s+(?:action\\s+)?(\\d{1,3})\\b")));

    /**
     * How near the END of the reasoning the last selection statement must sit,
     * counted in non-empty lines. A decision is the CONCLUSION: a statement
     * buried in the middle of an exploration is not one, and a truncated
     * reasoning blob regularly names candidate ids long before it cuts off. Six
     * lines leaves room for the trailing reasoning fence plus one caveat line.
     */
    private static final int CONCLUSION_WINDOW_LINES = 6;

    /**
     * The numbered action list of one decision prompt, with the entries kept
     * verbatim so a corrective prompt can restate the EXACT list the model was
     * offered (never a re-rendering that could drift from the prompt).
     */
    public static final class ActionList {
        private final List<Integer> ids;
        private final List<String> entries;

        ActionList(List<Integer> ids, List<String> entries) {
            this.ids = Collections.unmodifiableList(ids);
            this.entries = Collections.unmodifiableList(entries);
        }

        /** Entry ids in prompt order ({@code 0} = pass priority). */
        public List<Integer> ids() {
            return ids;
        }

        /**
         * Entry lines verbatim, in prompt order, each already carrying its
         * {@code "<id>. "} prefix and without its newline.
         */
        public List<String> entries() {
            return entries;
        }

        public int size() {
            return ids.size();
        }
    }

    /**
     * Extract the numbered action list from a decision prompt.
     *
     * <p>Reads the contiguous run of {@code "<id>. <description>"} lines directly
     * under {@code "=== AVAILABLE ACTIONS ==="} and stops at the first line that
     * is not such an entry — the section is followed by a blank line and the
     * {@code "You are player: …"} footer, so nothing after the list can leak in.
     *
     * @return the list, or null when the prompt carries no action list (a
     *         target-selection, mulligan, yes/no or free-text decision). Never
     *         throws.
     */
    public static ActionList parseActionList(String prompt) {
        if (prompt == null) return null;
        String[] lines = prompt.split("\n", -1);
        int header = -1;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].trim().equals(ACTION_LIST_HEADER)) {
                header = i;
                break;
            }
        }
        if (header < 0) return null;

        List<Integer> ids = new ArrayList<>();
        List<String> entries = new ArrayList<>();
        for (int i = header + 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().isEmpty()) {
                if (ids.isEmpty()) continue;   // tolerate blank padding right under the header
                break;                          // end of the list
            }
            Matcher m = ACTION_ENTRY.matcher(line);
            if (!m.matches()) break;
            ids.add(Integer.parseInt(m.group(1)));
            entries.add(line.trim());
        }
        if (ids.isEmpty()) return null;
        return new ActionList(ids, entries);
    }

    /**
     * The single action id the reasoning channel unambiguously selects, or null.
     *
     * <p>Unambiguous means: across the WHOLE reasoning, every explicit selection
     * statement (a decision-only line, a labelled decision line, or one of the
     * {@link #SELECTION_STATEMENTS} verbs) names the SAME id, that id is one of
     * the offered {@code allowedIds}, and the LAST statement sits inside the
     * conclusion window ({@link #CONCLUSION_WINDOW_LINES}: the final few
     * non-empty lines). Two statements naming different ids, a statement naming
     * an id that is not in the list, a decision buried mid-exploration, or no
     * statement at all return null — the caller then treats the completion as
     * the empty answer it is. Prose that merely mentions numbers (life totals,
     * turn numbers, rules text) is never a selection, so nothing can be mined out
     * of a paragraph.
     *
     * @return the selected id, or null when the reasoning does not pick exactly
     *         one offered action. Never throws.
     */
    public static Integer selectedActionId(String reasoning, List<Integer> allowedIds) {
        if (reasoning == null || allowedIds == null || allowedIds.isEmpty()) return null;
        // Non-empty lines only: fence markers and blank spacing must not move the
        // conclusion window away from the text that actually concludes.
        List<String> lines = new ArrayList<>();
        for (String raw : reasoning.split("\n", -1)) {
            String line = trimMarkdown(raw);
            if (!line.isEmpty()) lines.add(line);
        }
        Set<Integer> named = new LinkedHashSet<>();
        int lastStatement = -1;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            boolean matched = false;
            Matcher bare = ID_ONLY_LINE.matcher(line);
            if (bare.matches()) {
                named.add(Integer.parseInt(bare.group(1)));
                matched = true;
            } else {
                Matcher labelled = LABELLED_ID_LINE.matcher(line);
                if (labelled.matches()) {
                    named.add(Integer.parseInt(labelled.group(1)));
                    matched = true;
                } else {
                    for (Pattern statement : SELECTION_STATEMENTS) {
                        Matcher m = statement.matcher(line);
                        while (m.find()) {
                            named.add(Integer.parseInt(m.group(1)));
                            matched = true;
                        }
                    }
                }
            }
            if (matched) lastStatement = i;
        }
        if (named.size() != 1) return null;
        if (lastStatement < lines.size() - CONCLUSION_WINDOW_LINES) return null;
        Integer id = named.iterator().next();
        return allowedIds.contains(id) ? id : null;
    }

    /**
     * The one corrective prompt a decision gets when its answer channel came
     * back empty and the reasoning channel did not select exactly one action.
     *
     * <p>It carries the ORIGINAL prompt unchanged (the model needs the board
     * state it was asked about — the failed exchange is never stored in the
     * conversation history, so nothing else would put it back in context) and
     * restates the action list verbatim, followed by the one-token answer
     * contract. Nothing from the reasoning channel is quoted back: a corrective
     * prompt must not feed unvalidated reasoning into the next decision.
     *
     * @return the corrective prompt, or null when the prompt has no action list
     *         (there is nothing to restate, so no correction may be sent).
     */
    public static String buildActionListRetryPrompt(String prompt) {
        ActionList list = parseActionList(prompt);
        if (list == null) return null;
        StringBuilder sb = new StringBuilder(prompt.length() + 512 + list.size() * 48);
        sb.append(prompt);
        if (!prompt.endsWith("\n")) sb.append("\n");
        sb.append("\nYour previous response had no answer in the answer channel — only reasoning.")
                .append(" Decide now. This is the exact list of actions you may choose from:\n")
                .append(ACTION_LIST_HEADER).append("\n");
        for (String entry : list.entries()) {
            sb.append(entry).append("\n");
        }
        sb.append("\nReply with ONLY the number of the single action you choose")
                .append(" (for example: 3). Nothing else — no reasoning, no explanation,")
                .append(" no \"Decision:\" prefix.\n");
        return sb.toString();
    }

    /** Strip markdown emphasis and a trailing sentence period from one line. */
    private static String trimMarkdown(String raw) {
        if (raw == null) return "";
        String line = raw
                .replace("**", "")
                .replace("__", "")
                .replace("~~", "")
                .replace("`", "")
                .replace("*", "")
                .trim();
        while (line.endsWith(".") || line.endsWith(";") || line.endsWith("!")) {
            line = line.substring(0, line.length() - 1).trim();
        }
        return line;
    }
}
