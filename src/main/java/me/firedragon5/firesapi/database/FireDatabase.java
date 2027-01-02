package me.firedragon5.firesapi.database;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

public final class FireDatabase {
    @FunctionalInterface
    public interface RowMapper<T> {
        T map(ResultSet row) throws SQLException;
    }
    @FunctionalInterface
    private interface SqlTask<T> {
        T run() throws SQLException;
    }
    private final HikariDataSource dataSource;
    private final ExecutorService executor;
    private CompletableFuture<Void> closing;
    public FireDatabase(String jdbcUrl, String username, String password) {
        Objects.requireNonNull(jdbcUrl, "jdbcUrl");
        boolean sqlite = jdbcUrl.startsWith("jdbc:sqlite:");
        if (!sqlite && !jdbcUrl.startsWith("jdbc:mysql:")) {
            throw new IllegalArgumentException("Expected a SQLite or MySQL JDBC URL");
        }
        int poolSize = sqlite ? 1 : 4;
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(username);
        config.setPassword(password);
        config.setMaximumPoolSize(poolSize);
        config.setMinimumIdle(0);
        config.setInitializationFailTimeout(-1);
        dataSource = new HikariDataSource(config);
        executor = Executors.newFixedThreadPool(poolSize);
    }
    public CompletableFuture<Integer> update(String sql, Object... parameters) {
        Objects.requireNonNull(sql, "sql");
        Object[] values = parameters.clone();
        return submit(() -> {
            try (Connection connection = dataSource.getConnection();
                 PreparedStatement statement = connection.prepareStatement(sql)) {
                bind(statement, values);
                return statement.executeUpdate();
            }
        });
    }
    public <T> CompletableFuture<List<T>> query(String sql, RowMapper<T> mapper, Object... parameters) {
        Objects.requireNonNull(sql, "sql");
        Objects.requireNonNull(mapper, "mapper");
        Object[] values = parameters.clone();
        return submit(() -> {
            try (Connection connection = dataSource.getConnection();
                 PreparedStatement statement = connection.prepareStatement(sql)) {
                bind(statement, values);
                try (ResultSet rows = statement.executeQuery()) {
                    List<T> results = new ArrayList<>();
                    while (rows.next()) {
                        results.add(mapper.map(rows));
                    }
                    return results;
                }
            }
        });
    }
    private static void bind(PreparedStatement statement, Object[] parameters) throws SQLException {
        for (int i = 0; i < parameters.length; i++) {
            statement.setObject(i + 1, parameters[i]);
        }
    }
    private synchronized <T> CompletableFuture<T> submit(SqlTask<T> task) {
        if (closing != null) {
            return CompletableFuture.failedFuture(new IllegalStateException("Database is closing"));
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                return task.run();
            } catch (SQLException e) {
                throw new CompletionException(e);
            }
        }, executor);
    }
    public static <T> CompletableFuture<Void> onMainThread(
            Plugin plugin, CompletableFuture<T> future, BiConsumer<? super T, ? super Throwable> callback) {
        Objects.requireNonNull(plugin, "plugin");
        Objects.requireNonNull(future, "future");
        Objects.requireNonNull(callback, "callback");
        CompletableFuture<Void> result = new CompletableFuture<>();
        future.whenComplete((value, error) -> {
            try {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    try {
                        callback.accept(value, error);
                        result.complete(null);
                    } catch (RuntimeException | Error failure) {
                        result.completeExceptionally(failure);
                    }
                });
            } catch (RuntimeException failure) {
                result.completeExceptionally(failure);
            }
        });
        return result;
    }
    public synchronized CompletableFuture<Void> closeAsync() {
        if (closing == null) {
            executor.shutdown();
            closing = CompletableFuture.runAsync(() -> {
                try {
                    while (!executor.awaitTermination(1, TimeUnit.DAYS)) {
                        // Wait for accepted operations before closing their connections.
                    }
                    dataSource.close();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new CompletionException(e);
                }
            });
        }
        return closing;
    }
}