package com.resumatch.jd;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Chooses between the AI parser and the rule parser, and remembers what it
 * already read.
 *
 * <p>Order of preference: AI when a chat provider is configured, rules
 * otherwise. Both paths end in {@link ParsedJob#sanitise()}, so the caller never
 * has to think about caps or duplicates. A cache hit makes no AI call at all -
 * which is what keeps a seeker tapping "Re-score" from burning the free quota.</p>
 */
@Service
public class JdParserService {

    private static final Logger log = LoggerFactory.getLogger(JdParserService.class);

    private final JdAiParser aiParser;
    private final JdRuleParser ruleParser;
    private final JdParseCache cache;

    /** The constructor Spring injects. Marked explicitly because the class has
     *  a second, simpler one and Spring will not guess between them. */
    @org.springframework.beans.factory.annotation.Autowired
    public JdParserService(JdAiParser aiParser, JdRuleParser ruleParser) {
        this(aiParser, ruleParser, new JdParseCache());
    }

    /** Visible for tests, so a cache can be inspected or pre-filled. */
    public JdParserService(JdAiParser aiParser, JdRuleParser ruleParser, JdParseCache cache) {
        this.aiParser = aiParser;
        this.ruleParser = ruleParser;
        this.cache = cache;
    }

    /**
     * Parses a JD, preferring the AI parser when it is available.
     * {@code preferRules=true} forces the rule parser (used by tests and by
     * callers that want to know what the keywords alone say).
     */
    public ParsedJob parse(String jdText, String title, String company, boolean preferRules) {
        ParsedJob cached = cache.get(jdText, title, company);
        if (cached != null) {
            log.debug("jd: parse cache hit");
            return cached;
        }
        ParsedJob parsed;
        if (preferRules || !aiParser.isAvailable()) {
            parsed = ruleParser.parse(jdText, title, company);
        } else {
            // Keyword parse FIRST, because it is instant and always works. If the
            // AI then runs out of its time budget there is already a finished
            // answer to return, so the wait never ends in nothing.
            ParsedJob ruled = ruleParser.parse(jdText, title, company);
            parsed = aiParser.parse(jdText, title, company, ruled);
        }
        cache.put(jdText, title, company, parsed);
        return parsed;
    }

    public ParsedJob parse(String jdText, String title, String company) {
        return parse(jdText, title, company, false);
    }

    /** True when the next uncached parse would ask the chat model. */
    public boolean aiInUse() {
        return aiParser.isAvailable();
    }

    /** Visible for tests: proves a second identical call did not reach the model. */
    public JdParseCache cache() {
        return cache;
    }
}
