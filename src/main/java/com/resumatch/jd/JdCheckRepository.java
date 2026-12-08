package com.resumatch.jd;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface JdCheckRepository extends JpaRepository<JdCheckEntity, Long> {

    List<JdCheckEntity> findBySeekerIdOrderByCreatedAtDesc(Long seekerId);

    List<JdCheckEntity> findBySeekerIdOrderByCreatedAtDescIdDesc(Long seekerId);

    long countBySeekerId(Long seekerId);

    void deleteBySeekerIdAndIdNotIn(Long seekerId, List<Long> keepIds);
}
