package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi

import org.springframework.boot.SpringApplication
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.context.annotation.Bean
import org.springframework.scheduling.annotation.EnableAsync
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.security.concurrent.DelegatingSecurityContextRunnable

@ConfigurationPropertiesScan
@SpringBootApplication
@EnableAsync
class ElectronicMonitoringDataInsightsApi {
  @Bean(defaultCandidate = false)
  fun personSearchLeaseScheduler() = ThreadPoolTaskScheduler().apply {
    setThreadNamePrefix("person-search-lease-")
  }

  @Bean(defaultCandidate = false)
  fun personSearchCacheExecutor() = ThreadPoolTaskExecutor().apply {
    corePoolSize = 2
    maxPoolSize = 2
    queueCapacity = 32
    setThreadNamePrefix("person-search-prefetch-")
    setTaskDecorator { task -> DelegatingSecurityContextRunnable(task) }
  }
}

fun main(args: Array<String>) {
  SpringApplication.run(ElectronicMonitoringDataInsightsApi::class.java, *args)
}
