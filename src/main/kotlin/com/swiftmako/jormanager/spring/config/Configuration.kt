package com.swiftmako.jormanager.spring.config

import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.jackson.JorManagerJackson
import com.swiftmako.jormanager.model.NodeStats
import com.swiftmako.jormanager.services.PooltoolService
import com.swiftmako.jormanager.services.RestClientPooltoolService
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.net.URI
import java.net.http.HttpClient
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import liquibase.integration.spring.SpringLiquibase
import org.jetbrains.exposed.v1.jdbc.Database
import org.springframework.beans.factory.annotation.Value
import org.springframework.beans.factory.config.ConfigurableBeanFactory
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.context.annotation.Scope
import org.springframework.http.client.ClientHttpRequestFactory
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.springframework.web.client.RestClient
import tools.jackson.databind.json.JsonMapper

internal class JdkBackedRestClientBuilder(
    private val delegate: RestClient.Builder,
    internal var httpClient: HttpClient?,
) : RestClient.Builder by delegate {
    override fun baseUrl(baseUrl: String): RestClient.Builder {
        delegate.baseUrl(baseUrl)
        return this
    }

    override fun baseUrl(baseUrl: URI): RestClient.Builder {
        delegate.baseUrl(baseUrl)
        return this
    }

    override fun requestFactory(requestFactory: ClientHttpRequestFactory): RestClient.Builder {
        httpClient = null
        delegate.requestFactory(requestFactory)
        return this
    }

    override fun clone(): RestClient.Builder = JdkBackedRestClientBuilder(delegate.clone(), httpClient)
}

@Configuration
@EnableTransactionManagement
class Configuration {
    @Bean
    @Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
    @org.springframework.context.annotation.Lazy(value = false)
    fun getDataSource(
        @Value("\${spring.datasource.url}") jdbcUrl: String,
        @Value("\${spring.datasource.username}") dataSourceUser: String,
        @Value("\${spring.datasource.password}") dataSourcePassword: String,
    ): DataSource {
        val hikariConfig = HikariConfig()
        // hikariConfig.dataSourceClassName = "org.postgresql.ds.PGSimpleDataSource"
        hikariConfig.jdbcUrl = jdbcUrl
        hikariConfig.username = dataSourceUser
        hikariConfig.password = dataSourcePassword

        hikariConfig.isAutoCommit = false
        hikariConfig.connectionTimeout = 120_000L
        hikariConfig.maximumPoolSize = 30
        hikariConfig.minimumIdle = 5
        hikariConfig.maxLifetime = 600_000L // 10 minutes
        hikariConfig.validationTimeout = 12_000L
        hikariConfig.idleTimeout = 12_000L
        hikariConfig.leakDetectionThreshold = 120_000L

        val ds = HikariDataSource(hikariConfig)
        Database.connect(ds)
        return ds
    }

    @Bean
    @Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
    fun liquibase(
        dataSource: DataSource,
        @Value("\${spring.liquibase.change-log}") changeLog: String,
    ): SpringLiquibase =
        SpringLiquibase().apply {
            this.dataSource = dataSource
            this.changeLog = changeLog
        }

    @Bean
    fun jsonMapperBuilderCustomizer(): JsonMapperBuilderCustomizer =
        JsonMapperBuilderCustomizer { builder ->
            JorManagerJackson.configureBuilder(builder)
        }

    @Bean
    @Primary
    @Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
    fun getJsonMapper(): JsonMapper = JorManagerJackson.createJsonMapper()

    @Bean("lenientJsonMapper")
    @Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
    fun getLenientJsonMapper(): JsonMapper = JorManagerJackson.createLenientJsonMapper()

    @Bean
    @Primary
    @Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
    fun getRestClientBuilder(jsonMapper: JsonMapper = getJsonMapper()): RestClient.Builder = createRestClientBuilder(jsonMapper)

    @Bean("noRedirectRestClientBuilder")
    @Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
    fun noRedirectRestClientBuilder(jsonMapper: JsonMapper = getJsonMapper()): RestClient.Builder = createNoRedirectRestClientBuilder(jsonMapper)

    @Bean
    @Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
    fun getPooltoolService(restClientBuilder: RestClient.Builder): PooltoolService =
        RestClientPooltoolService(
            restClientBuilder
                .clone()
                .baseUrl("https://api.pooltool.io")
                .build(),
        )

    @Bean("nodesChannel")
    @Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
    fun getNodesBroadcastChannel(): MutableSharedFlow<Node> = MutableSharedFlow(extraBufferCapacity = 64)

    @Bean("refreshWalletChannel")
    @Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
    fun getRefreshWalletChannel(): MutableStateFlow<Long?> = MutableStateFlow(null)

    @Bean
    @Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
    fun argonPasswordEncoder(): Argon2PasswordEncoder = Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8()

    @Bean("latestNodeStats")
    @Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
    fun getLatestNodeStats(): AtomicReference<NodeStats?> = AtomicReference(null)

    @Bean("kesPendingRestartNodeIds")
    @Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
    fun getKesPendingRestartNodeIds(): MutableSet<Long> = ConcurrentHashMap.newKeySet()

    @Bean("topologyPendingReloadNodeIds")
    @Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
    fun getTopologyPendingReloadNodeIds(): MutableSet<Long> = ConcurrentHashMap.newKeySet()

    @Bean("leiosPendingRestartNodeIds")
    @Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
    fun getLeiosPendingRestartNodeIds(): MutableSet<Long> = ConcurrentHashMap.newKeySet()

    @Bean("configPendingRestartNodeIds")
    @Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
    fun getConfigPendingRestartNodeIds(): MutableSet<Long> = ConcurrentHashMap.newKeySet()

    companion object {
        const val DEFAULT_HTTP_TIMEOUT_SECONDS = 10L

        fun createRestClientBuilder(
            jsonMapper: JsonMapper = JorManagerJackson.createJsonMapper(),
        ): RestClient.Builder =
            createJdkRestClientBuilder(
                redirectPolicy = HttpClient.Redirect.ALWAYS,
                jsonMapper = jsonMapper,
            )

        fun createNoRedirectRestClientBuilder(
            jsonMapper: JsonMapper = JorManagerJackson.createJsonMapper(),
        ): RestClient.Builder =
            createJdkRestClientBuilder(
                redirectPolicy = HttpClient.Redirect.NEVER,
                jsonMapper = jsonMapper,
            )

        private fun createJdkRestClientBuilder(
            redirectPolicy: HttpClient.Redirect,
            jsonMapper: JsonMapper,
        ): RestClient.Builder {
            val httpClient =
                HttpClient
                    .newBuilder()
                    .connectTimeout(Duration.ofSeconds(DEFAULT_HTTP_TIMEOUT_SECONDS))
                    .followRedirects(redirectPolicy)
                    .build()
            val requestFactory =
                JdkClientHttpRequestFactory(httpClient).apply {
                    setReadTimeout(Duration.ofSeconds(DEFAULT_HTTP_TIMEOUT_SECONDS))
                }
            val builder =
                RestClient
                    .builder()
                    .requestFactory(requestFactory)
                    .configureMessageConverters { converters ->
                        converters.withJsonConverter(JorManagerJackson.createHttpMessageConverter(jsonMapper))
                    }
            return JdkBackedRestClientBuilder(builder, httpClient)
        }
    }
}
