package com.oneulmwohae.daily;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * 프로세스를 "N번째 쓰기 커밋 직전/직후"에 강제 종료한다 ({@code Runtime.halt}: 종료 훅도 돌지 않으니 kill -9 와 같다).
 * 배치가 남기는 모든 상태(업무 데이터와 실행 기록)는 커밋으로만 DB에 남으므로, 커밋 경계를 하나씩 다 죽여 보면
 * "어디서 죽어도 다시 돌리면 맞는가"를 빠짐없이 확인할 수 있다.
 * <ul>
 *   <li>{@code crash.commit} — 몇 번째 쓰기 커밋에서 죽을지 (0 이면 죽지 않고 커밋 목록만 출력)</li>
 *   <li>{@code crash.when} — {@code before}: 커밋하기 직전(그 트랜잭션은 롤백), {@code after}: 커밋한 직후</li>
 * </ul>
 * 쓰기가 없는(읽기만 한) 트랜잭션은 세지 않는다. 그 커밋 앞뒤에서 죽는 것은 바로 앞 쓰기 커밋 뒤에 죽는 것과 같다.
 */
public final class CommitCrasher {

    private static final Pattern WRITE = Pattern.compile(
            "^\\s*(INSERT\\s+INTO|UPDATE|DELETE\\s+FROM)\\s+([A-Za-z_][A-Za-z0-9_.]*)", Pattern.CASE_INSENSITIVE);

    private static volatile boolean armed;
    private static final AtomicInteger commits = new AtomicInteger();
    private static final int crashAt = Integer.getInteger("crash.commit", 0);
    private static final boolean after = !"before".equals(System.getProperty("crash.when", "after"));

    private CommitCrasher() {
    }

    /** 지금부터 커밋을 센다 (앱 기동 중의 Flyway·다른 Job 커밋은 세지 않기 위해). */
    public static void arm() {
        commits.set(0);
        armed = true;
    }

    public static void disarm() {
        armed = false;
    }

    /** 앱의 DataSource 빈을 감싼다. 자식 프로세스에서만 등록한다. */
    public static final class PostProcessor implements BeanPostProcessor {
        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (bean instanceof DataSource ds && !(bean instanceof Counting)) {
                return new Counting(ds);
            }
            return bean;
        }
    }

    static final class Counting extends DelegatingDataSource {
        Counting(DataSource target) {
            super(target);
        }

        @Override
        public Connection getConnection() throws SQLException {
            return wrap(super.getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return wrap(super.getConnection(username, password));
        }
    }

    private static Connection wrap(Connection target) {
        Set<String> writes = new LinkedHashSet<>();
        return (Connection) Proxy.newProxyInstance(CommitCrasher.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "prepareStatement", "prepareCall" -> note(writes, (String) args[0]);
                        case "createStatement" -> {
                            return wrap((Statement) invoke(target, method, args), writes);
                        }
                        case "commit" -> {
                            onCommit(writes, () -> invoke(target, method, args));
                            writes.clear();
                            return null;
                        }
                        case "rollback" -> {
                            if (args == null || args.length == 0) writes.clear();
                        }
                        case "close" -> writes.clear();
                        default -> {
                        }
                    }
                    return invoke(target, method, args);
                });
    }

    private static Statement wrap(Statement target, Set<String> writes) {
        return (Statement) Proxy.newProxyInstance(CommitCrasher.class.getClassLoader(), new Class<?>[]{Statement.class},
                (proxy, method, args) -> {
                    if (args != null && args.length > 0 && args[0] instanceof String sql
                            && (method.getName().startsWith("execute") || method.getName().equals("addBatch"))) {
                        note(writes, sql);
                    }
                    return invoke(target, method, args);
                });
    }

    private static void note(Set<String> writes, String sql) {
        Matcher m = WRITE.matcher(sql);
        if (m.find()) {
            String verb = m.group(1).toUpperCase(Locale.ROOT).split("\\s+")[0];
            writes.add(verb + " " + m.group(2).toLowerCase(Locale.ROOT));
        }
    }

    private interface Commit {
        void run() throws Throwable;
    }

    private static void onCommit(Set<String> writes, Commit commit) throws Throwable {
        if (!armed || writes.isEmpty()) {
            commit.run();
            return;
        }
        int n = commits.incrementAndGet();
        System.out.println("COMMIT " + n + " " + String.join(" + ", writes));
        if (n == crashAt && !after) die(n, "직전");
        commit.run();
        if (n == crashAt && after) die(n, "직후");
    }

    private static void die(int n, String when) {
        System.out.println("CRASH " + n + " " + when);
        System.out.flush();
        Runtime.getRuntime().halt(137);
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
