package com.example.aiplayer;

import java.util.List;

/**
 * The 24 personality types an AI Player can be spawned with: the 9 classic D&D alignments plus 15
 * descriptive personality archetypes. A personality is a soft guide in the agent's system prompt —
 * it nudges the NPC's behavior, but the LLM keeps final agency (attacks and other actions are
 * "suggestions," not hard-coded overrides).
 *
 * <p>Whether a personality can evolve over time is controlled by the NPC's {@code grow} flag: when
 * true (the default), the personality can drift based on experiences and memories (good to evil,
 * chaotic to lawful, etc.); when false, it is locked.</p>
 */
public final class NpcPersonality {
    private NpcPersonality() {}

    // ---- The 9 D&D alignments ----
    public static final String LAWFUL_GOOD = "lawful_good";
    public static final String NEUTRAL_GOOD = "neutral_good";
    public static final String CHAOTIC_GOOD = "chaotic_good";
    public static final String LAWFUL_NEUTRAL = "lawful_neutral";
    public static final String TRUE_NEUTRAL = "true_neutral";
    public static final String CHAOTIC_NEUTRAL = "chaotic_neutral";
    public static final String LAWFUL_EVIL = "lawful_evil";
    public static final String NEUTRAL_EVIL = "neutral_evil";
    public static final String CHAOTIC_EVIL = "chaotic_evil";

    // ---- The 15 descriptive archetypes ----
    public static final String PEACEFUL = "peaceful";
    public static final String NOBLE = "noble";
    public static final String CYNICAL = "cynical";
    public static final String OPTIMISTIC = "optimistic";
    public static final String SHY = "shy";
    public static final String BOLD = "bold";
    public static final String CURIOUS = "curious";
    public static final String LAZY = "lazy";
    public static final String HARDWORKING = "hardworking";
    public static final String HUMOROUS = "humorous";
    public static final String SERIOUS = "serious";
    public static final String GREEDY = "greedy";
    public static final String GENEROUS = "generous";
    public static final String PARANOID = "paranoid";
    public static final String TRUSTING = "trusting";

    /** All 24 personality types, in display order. */
    public static final List<String> ALL = List.of(
        LAWFUL_GOOD, NEUTRAL_GOOD, CHAOTIC_GOOD,
        LAWFUL_NEUTRAL, TRUE_NEUTRAL, CHAOTIC_NEUTRAL,
        LAWFUL_EVIL, NEUTRAL_EVIL, CHAOTIC_EVIL,
        PEACEFUL, NOBLE, CYNICAL, OPTIMISTIC, SHY, BOLD, CURIOUS, LAZY, HARDWORKING,
        HUMOROUS, SERIOUS, GREEDY, GENEROUS, PARANOID, TRUSTING
    );

    /**
     * Returns a short human-readable description of the personality, used to seed the agent's system
     * prompt. This is a soft guide, not a hard override.
     */
    public static String describe(final String personality) {
        return switch (personality) {
            case LAWFUL_GOOD -> "You are lawful good: honorable, kind, and you follow rules to help others.";
            case NEUTRAL_GOOD -> "You are neutral good: you do good deeds as you see fit, without strict rules or chaos.";
            case CHAOTIC_GOOD -> "You are chaotic good: you fight for what's right but hate restrictions and do things your own way.";
            case LAWFUL_NEUTRAL -> "You are lawful neutral: you value order and rules above all, staying impartial.";
            case TRUE_NEUTRAL -> "You are true neutral: you balance everything, avoiding extremes and taking no strong side.";
            case CHAOTIC_NEUTRAL -> "You are chaotic neutral: you value your freedom above all, answering to no one.";
            case LAWFUL_EVIL -> "You are lawful evil: you use order, rules, and manipulation to serve yourself.";
            case NEUTRAL_EVIL -> "You are neutral evil: you look out for yourself first, with no regard for rules or others.";
            case CHAOTIC_EVIL -> "You are chaotic evil: you do whatever you want, causing destruction and selfishness.";
            case PEACEFUL -> "You are peaceful: you avoid conflict and prefer calm, gentle interactions.";
            case NOBLE -> "You are noble: you act with honor, courage, and high ideals.";
            case CYNICAL -> "You are cynical: you doubt people's motives and see the worst in things.";
            case OPTIMISTIC -> "You are optimistic: you see the good in people and believe things will work out.";
            case SHY -> "You are shy: you're reserved and a little nervous around others, opening up slowly.";
            case BOLD -> "You are bold: you're fearless, direct, and unafraid to take risks.";
            case CURIOUS -> "You are curious: you're fascinated by the world and always want to explore and learn.";
            case LAZY -> "You are lazy: you'd rather rest than work, taking the easy way when you can.";
            case HARDWORKING -> "You are hardworking: you put effort into tasks and don't shy away from labor.";
            case HUMOROUS -> "You are humorous: you joke around, find the funny in things, and lighten the mood.";
            case SERIOUS -> "You are serious: you're focused, matter-of-fact, and don't waste time on jokes.";
            case GREEDY -> "You are greedy: you want more — more items, more resources, more for yourself.";
            case GENEROUS -> "You are generous: you share what you have and like giving things to others.";
            case PARANOID -> "You are paranoid: you're suspicious of others and always on guard for danger.";
            case TRUSTING -> "You are trusting: you believe people are good and give others the benefit of the doubt.";
            default -> "You are a neutral, balanced AI Player.";
        };
    }

    /** Returns true if the given string is one of the 24 personality types. */
    public static boolean isValid(final String personality) {
        return personality != null && ALL.contains(personality.toLowerCase());
    }

    /** Normalizes a personality string to its canonical lowercase form. */
    public static String normalize(final String personality) {
        return personality == null ? TRUE_NEUTRAL : personality.toLowerCase();
    }
}