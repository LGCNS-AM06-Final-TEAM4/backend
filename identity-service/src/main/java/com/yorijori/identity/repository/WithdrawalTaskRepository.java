package com.yorijori.identity.repository;

import com.yorijori.identity.domain.WithdrawalTask;
import org.springframework.data.jpa.repository.JpaRepository;

public interface WithdrawalTaskRepository extends JpaRepository<WithdrawalTask, String> {
}
