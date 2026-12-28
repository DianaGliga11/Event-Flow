package com.eventflow.eventflow.transaction;

import com.mysql.cj.jdbc.MysqlXADataSource;
import org.postgresql.xa.PGXADataSource;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.sql.XAConnection;
import java.sql.SQLException;

@Component
public class XaConnectionProvider {
    private final PGXADataSource postgresDataSource;
    private final MysqlXADataSource mysqlDataSource;

    public XaConnectionProvider(@Value("${eventflow.datasource.postgres.url}") String postgresUrl,
                                @Value("${eventflow.datasource.postgres.username}") String postgresUser,
                                @Value("${eventflow.datasource.postgres.password}") String postgresPassword,

                                @Value("${eventflow.datasource.mysql.url}") String mysqlUrl,
                                @Value("${eventflow.datasource.mysql.username}") String mysqlUser,
                                @Value("${eventflow.datasource.mysql.password}") String mysqlPassword) {
        postgresDataSource = new PGXADataSource();
        postgresDataSource.setURL(postgresUrl);
        postgresDataSource.setUser(postgresUser);
        postgresDataSource.setPassword(postgresPassword);
        mysqlDataSource = new MysqlXADataSource();
        mysqlDataSource.setURL(mysqlUrl);
        mysqlDataSource.setUser(mysqlUser);
        mysqlDataSource.setPassword(mysqlPassword);
    }

    public XAConnection openPostgresConnection() throws SQLException {
        return postgresDataSource.getXAConnection();
    }

    public XAConnection openMysqlConnection() throws SQLException {
        return mysqlDataSource.getXAConnection();
    }
}
