package com.weibo.talentintroduction.enterprise.repository

import com.weibo.talentintroduction.enterprise.domain.Enterprise
import org.springframework.data.repository.CrudRepository

interface EnterpriseRepository : CrudRepository<Enterprise, Long> {
    fun findByName(name: String): Enterprise?
    fun findAllByOrderByIdAsc(): List<Enterprise>
}
