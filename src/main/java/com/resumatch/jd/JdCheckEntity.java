package com.resumatch.jd;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * One row per "check a job" run, so the seeker can see what they tried recently.
 *
 * <p>Deliberately small. It holds the title and company the seeker typed, a
 * SHA-256 of the JD text (to spot a repeat without keeping the text), the score
 * and its label, and when it happened. There is <b>no</b> JD body and <b>no</b>
 * resume text in this table: neither is needed to show "Backend Engineer · 78 ·
 * Good match · 8 Dec", and a pasted advert can contain anything, including
 * personal details the seeker did not mean to share.</p>
 */
@Entity
@Table(name = "jd_checks", indexes = {
        @Index(name = "idx_jd_checks_seeker", columnList = "seeker_id, created_at")
})
public class JdCheckEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;

    @Column(name = "seeker_id", nullable = false)
    public Long seekerId;

    @Column(length = 200)
    public String title;

    @Column(length = 200)
    public String company;

    /** SHA-256 of the pasted text. Never the text itself. */
    @Column(name = "jd_hash", length = 64)
    public String jdHash;

    @Column(name = "final_score")
    public Double finalScore;

    @Column(length = 40)
    public String label;

    @Column(name = "created_at", nullable = false)
    public Instant createdAt = Instant.now();
}
