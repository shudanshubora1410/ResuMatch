/*
 * Shared score rendering.
 *
 * The My Scores page and the "Check a job" page show the same thing: a score,
 * a plain sentence, required/bonus chips, skills the AI found, what would raise
 * it, and how it was calculated. Rather than keep two copies of that markup -
 * which drift the first time one is edited - both pages call into here.
 *
 * Every function returns an HTML string and is pure: it reads its argument and
 * nothing else. The caller decides where to put the result and what to wire up
 * afterwards. Numbers are whole numbers everywhere they face the user; the raw
 * float is only used for its own rounding.
 *
 * Depends on helpers in /js/app.js: escapeHtml, fmtScore, matchLabel,
 * matchLabelKey.
 */
(function (global) {
  'use strict';

  var DEFAULT_WEIGHTS = '70% from keyword matching, 30% from AI meaning-matching';

  function num(v) {
    var n = Number(v);
    return isFinite(n) ? n : 0;
  }

  /* ------------------------------------------------------------------ header */

  /**
   * Big number + label + one sentence.
   * s:   the score record (totalScore, ruleScore, semanticAvailable, ...)
   * d:   the display block (label, summary, weightsLine, stale, computedAt)
   * opts.eyebrow: small line above the label (job title · company)
   * opts.staleText: the sentence shown when the score is old ('' to hide)
   */
  function headerHtml(s, d, opts) {
    opts = opts || {};
    d = d || {};
    var total = num(s.totalScore != null ? s.totalScore : s.total);
    var key = matchLabelKey(total);
    var stale = opts.staleText || '';
    return '' +
      '<div class="ms-detail-head">' +
        '<div class="ms-detail-title">' +
          (opts.eyebrow ? '<p class="meta">' + opts.eyebrow + '</p>' : '') +
          '<h2 class="ms-headline">' + escapeHtml(d.label || matchLabel(total)) + '</h2>' +
          '<p class="ms-summary">' + escapeHtml(d.summary || '') + '</p>' +
          (stale ? '<p class="ms-stale">' + escapeHtml(stale) + '</p>' : '') +
        '</div>' +
        '<div class="ms-big-score ms-big-' + key + '">' +
          '<span class="ms-score-num">' + fmtScore(total) + '</span>' +
          '<span class="ms-score-of">/ 100</span>' +
        '</div>' +
      '</div>';
  }

  /* ---------------------------------------------------------- required/bonus */

  function chipsBlock(d, s) {
    d = d || {};
    s = s || {};
    var mustTotal = d.mustTotal || 0;
    var mustMatched = d.mustMatched || 0;
    var niceTotal = d.niceTotal || 0;
    var niceMatched = d.niceMatched || 0;
    if (!mustTotal && !niceTotal) {
      return '';
    }
    var matched = s.matchedSkills || {};
    var missing = s.missingSkills || {};
    // Colour must never be the only signal: every chip carries a visible mark
    // and a screen-reader label saying which side it is on.
    function chipList(list, cls, title, glyph) {
      return (list || []).map(function (x) {
        return '<span class="chip ' + cls + '" title="' + title + '">' +
          '<span class="chip-mark" aria-hidden="true">' + glyph + '</span>' +
          '<span class="ms-sr">' + title + ': </span>' +
          escapeHtml(x) + '</span>';
      }).join('');
    }
    var mustHtml = chipList(matched.mustHave, 'match', 'You have this', '✓') +
                   chipList(missing.mustHave, 'miss', 'Missing', '✕');
    var niceHtml = chipList(matched.niceToHave, 'match', 'You have this', '✓') +
                   chipList(missing.niceToHave, 'nice', 'Missing', '✕');

    return '' +
      '<section class="ms-section">' +
        '<h3 class="ms-h3">Required skills</h3>' +
        (mustTotal
          ? '<p class="ms-count">You have <b>' + mustMatched + '</b> of <b>' + mustTotal + '</b>.</p>'
          : '<p class="ms-count">This job lists no required skills.</p>') +
        '<div class="chips ms-chips">' + (mustHtml || '<span class="muted">None listed.</span>') + '</div>' +
        (niceTotal
          ? '<h3 class="ms-h3" style="margin-top: 28px;">Bonus skills</h3>' +
            '<p class="ms-count">You have <b>' + niceMatched + '</b> of <b>' + niceTotal + '</b>.</p>' +
            '<div class="chips ms-chips">' + (niceHtml || '<span class="muted">None listed.</span>') + '</div>'
          : '') +
      '</section>';
  }

  /* --------------------------------------------------------------- AI skills */

  /** Hidden completely when nothing was verified - never an empty heading. */
  function aiBlock(d) {
    d = d || {};
    var found = (d.aiSkills || []).filter(function (a) { return a && a.skill; });
    if (!found.length) {
      return '';
    }
    return '' +
      '<section class="ms-section ms-ai">' +
        '<h3 class="ms-h3">Skills the AI found in your resume</h3>' +
        '<p class="ms-hint">Not written as exact keywords, but your resume supports them. ' +
          'The quote is what the checker read.</p>' +
        '<ul class="ms-ai-list">' +
          found.map(function (a) {
            return '<li><span class="chip match">' + escapeHtml(a.skill) + '</span>' +
              (a.quote ? '<q class="ms-quote">' + escapeHtml(a.quote) + '</q>' : '') + '</li>';
          }).join('') +
        '</ul>' +
      '</section>';
  }

  /* ---------------------------------------------------------- recommendations */

  function recommendationsBlock(d) {
    d = d || {};
    var required = d.addRequired || [];
    var bonus = d.addBonus || [];
    var lines = d.recommendations || [];
    if (!required.length && !bonus.length && !lines.length) {
      return '';
    }
    // Chips answer "what", the numbered sentences answer "how".
    var advice = lines.length
      ? '<ol class="ms-rec-list">' + lines.map(function (r) {
          return '<li>' + escapeHtml(r) + '</li>';
        }).join('') + '</ol>'
      : '';
    return '' +
      '<section class="ms-section">' +
        '<h3 class="ms-h3">What would raise this score</h3>' +
        (required.length
          ? '<p class="ms-add-line">Add these missing required skills: ' +
            required.map(function (x) { return '<span class="chip miss">' + escapeHtml(x) + '</span>'; }).join(' ') +
            '</p>'
          : '') +
        (bonus.length
          ? '<p class="ms-add-line">Bonus skills worth adding: ' +
            bonus.map(function (x) { return '<span class="chip nice">' + escapeHtml(x) + '</span>'; }).join(' ') +
            '</p>'
          : '') +
        advice +
      '</section>';
  }

  /* ------------------------------------------------------ how was this scored */

  /**
   * Collapsed by default. The weight sentence comes from the API so it tracks
   * resumatch.semantic.hybrid-weight instead of claiming 70/30 forever.
   */
  function explainBlock(s, d) {
    d = d || {};
    s = s || {};
    var rule = s.ruleScore == null ? s.totalScore : s.ruleScore;
    var avail = !!s.semanticAvailable;
    var sem = s.semanticScore;
    var exp = {};
    try { exp = JSON.parse(s.explanation || '{}'); } catch (_) { exp = {}; }
    function barWidth(val, outOf) {
      return Math.max(0, Math.min(100, (num(val) / (num(outOf) || 100)) * 100));
    }
    function part(label, val, outOf) {
      return '<div class="ms-exp-row">' +
        '<span class="ms-exp-label">' + label + '</span>' +
        '<span class="ms-exp-bar"><i style="width:' + barWidth(val, outOf) + '%"></i></span>' +
        '<span class="ms-exp-val">' + fmtScore(val) + ' / ' + outOf + '</span>' +
        '</div>';
    }
    function outOf(partName, fallback) {
      return exp[partName] ? Math.round(exp[partName].outOf) : fallback;
    }
    return '' +
      '<details class="ms-explain">' +
        '<summary>How was this calculated?</summary>' +
        '<div class="ms-explain-body">' +
          '<p class="ms-hint">' + escapeHtml(d.weightsLine || DEFAULT_WEIGHTS) +
            '. Every number below is out of its own maximum.</p>' +
          part('Keywords', rule, 100) +
          part('AI meaning', avail ? sem : 0, 100) +
          (!avail ? '<p class="ms-note">AI check unavailable, score uses keywords only.</p>' : '') +
          '<h4 class="ms-h4">Score parts</h4>' +
          part('Required skills', exp.mustHave && exp.mustHave.score, outOf('mustHave', 50)) +
          part('Bonus skills', exp.niceToHave && exp.niceToHave.score, outOf('niceToHave', 20)) +
          part('Experience', exp.experience && exp.experience.score, outOf('experience', 15)) +
          part('Education', exp.education && exp.education.score, outOf('education', 5)) +
          part('Formatting', exp.formatting && exp.formatting.score, outOf('formatting', 10)) +
        '</div>' +
      '</details>';
  }

  /* ------------------------------------------------------------- whole panel */

  /**
   * Everything below the header, in the order the My Scores page shows it.
   * Returns [html, hasSimulator] so the caller knows whether to wire the input.
   */
  function bodyHtml(s, d, opts) {
    opts = opts || {};
    var html = chipsBlock(d, s) + aiBlock(d) + recommendationsBlock(d) + explainBlock(s, d);
    if (opts.simulator) {
      html += simulatorBlock();
    }
    return html;
  }

  /* -------------------------------------------------------------- simulator */

  function simulatorBlock() {
    return '' +
      '<section class="simulator ms-sim">' +
        '<h3 class="ms-h3" style="margin-bottom: 4px;">Try adding a skill</h3>' +
        '<p class="ms-hint">See what your score would be if you also had a skill. Nothing is saved.</p>' +
        '<div class="ms-sim-form">' +
          '<label class="ms-sr" for="hypo">Skill to try</label>' +
          '<input class="input" id="hypo" placeholder="e.g. Docker" autocomplete="off" />' +
          '<button class="btn primary" id="runHypo" type="button">See new score</button>' +
        '</div>' +
        '<div id="hypoResult" class="ms-sim-result" hidden></div>' +
      '</section>';
  }

  /* --------------------------------------------------------- number format */

  /** "Calculated on 8 Dec 2026 with an older version." */
  function staleText(d) {
    var when = d && d.computedAt
      ? new Date(d.computedAt).toLocaleDateString('en-GB', { day: 'numeric', month: 'short', year: 'numeric' })
      : 'an earlier date';
    return 'Calculated on ' + when + ' with an older version.';
  }

  global.ScoreView = {
    headerHtml: headerHtml,
    chipsBlock: chipsBlock,
    aiBlock: aiBlock,
    recommendationsBlock: recommendationsBlock,
    explainBlock: explainBlock,
    bodyHtml: bodyHtml,
    simulatorBlock: simulatorBlock,
    staleText: staleText,
    DEFAULT_WEIGHTS: DEFAULT_WEIGHTS
  };
})(window);
