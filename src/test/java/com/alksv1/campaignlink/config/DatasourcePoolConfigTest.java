package com.alksv1.campaignlink.config;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:datasource_pool_config_test;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
class DatasourcePoolConfigTest {

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private Environment environment;

    @Test
    void bindsExplicitHikariPoolAndTimeoutBounds() {
        assertThat(dataSource).isInstanceOf(HikariDataSource.class);
        HikariDataSource hikari = (HikariDataSource) dataSource;

        assertThat(hikari.getPoolName()).isEqualTo("campaign-link-hikari");
        assertThat(hikari.getMaximumPoolSize()).isEqualTo(20);
        assertThat(hikari.getMinimumIdle()).isEqualTo(10);
        assertThat(hikari.getConnectionTimeout()).isEqualTo(3_000L);
        assertThat(hikari.getValidationTimeout()).isEqualTo(2_000L);
        assertThat(hikari.getIdleTimeout()).isEqualTo(300_000L);
        assertThat(hikari.getMaxLifetime()).isEqualTo(1_800_000L);

        Properties dsProps = hikari.getDataSourceProperties();
        assertThat(dsProps.getProperty("connectTimeout")).isEqualTo("2000");
        assertThat(dsProps.getProperty("socketTimeout")).isEqualTo("5000");

        assertThat(jdbcTemplate.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
    }

    @Test
    void bindsMySqlSessionTimeZoneWhenJdbcUrlIsOverridden() {
        Properties properties = ((HikariDataSource) dataSource).getDataSourceProperties();
        assertThat(properties.getProperty("connectionTimeZone")).isEqualTo("+08:00");
        assertThat(properties.getProperty("forceConnectionTimeZoneToSession")).isEqualTo("true");
    }

    @Test
    void bindsDefaultTransactionAndTomcatConnectionTimeouts() {
        assertThat(transactionManager).isInstanceOf(AbstractPlatformTransactionManager.class);
        AbstractPlatformTransactionManager abstractTxManager = (AbstractPlatformTransactionManager) transactionManager;
        assertThat(abstractTxManager.getDefaultTimeout()).isEqualTo(5);

        assertThat(environment.getProperty("spring.transaction.default-timeout", Integer.class)).isEqualTo(5);
        assertThat(environment.getProperty("server.tomcat.connection-timeout", Duration.class))
                .isEqualTo(Duration.ofSeconds(5));
    }
}
