package com.weibo.talentintroduction.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.ConstructorBinding
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration

@ConstructorBinding
@ConfigurationProperties(prefix = "talent-introduction.candidate-quality-gate")
data class CandidateQualityGateProperties(
    val enabled: Boolean = false,
    val minRecentYears: Int = 5,
    val minHIndexForUnverified: Int = 10,
    val minCitationsForUnverified: Int = 200
)

@Configuration
@EnableConfigurationProperties(CandidateQualityGateProperties::class)
class CandidateQualityGatePropertiesConfig
