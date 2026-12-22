import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.SortedMap;
import net.sf.hajdbc.DatabaseCluster;
import net.sf.hajdbc.MockDatabase;
import net.sf.hajdbc.balancer.load.LoadBalancer;
import net.sf.hajdbc.dialect.h2.H2Dialect;
import net.sf.hajdbc.invocation.InvocationStrategies;
import net.sf.hajdbc.invocation.Invoker;
import net.sf.hajdbc.sql.ProxyFactory;
import net.sf.hajdbc.sql.SQLExceptionFactory;
import org.junit.Test;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/** Characterizes the pre-fix strategies only. Keep outside the normal regression suite. */
@SuppressWarnings("unchecked")
public class H2ValidationRepro {
    @org.junit.BeforeClass public static void reportOrigin() {
        System.out.println("InvocationStrategies source: " +
            InvocationStrategies.class.getProtectionDomain().getCodeSource().getLocation());
    }

    private final MockDatabase a = new MockDatabase("a", 1);
    private final MockDatabase b = new MockDatabase("b", 1);
    private final DatabaseCluster<Void, MockDatabase> cluster = mock(DatabaseCluster.class);

    private <T, R> void reproduce(InvocationStrategies strategy, T first, T second,
                                  Invoker<Void, MockDatabase, T, R, SQLException> operation,
                                  MockDatabase failed) throws SQLException {
        Map<MockDatabase, T> entries = new LinkedHashMap<>();
        entries.put(a, first);
        entries.put(b, second);
        LoadBalancer<Void, MockDatabase> balancer = new LoadBalancer<>(entries.keySet());
        when(cluster.getBalancer()).thenReturn(balancer);
        when(cluster.getDialect()).thenReturn(new H2Dialect());
        when(cluster.deactivate(failed, null)).thenAnswer(call -> balancer.remove(failed));
        ProxyFactory<Void, MockDatabase, T, SQLException> factory = mock(ProxyFactory.class);
        when(factory.getDatabaseCluster()).thenReturn(cluster);
        when(factory.getExceptionFactory()).thenReturn(new SQLExceptionFactory());
        when(factory.entries()).thenReturn(entries.entrySet());
        when(factory.get(a)).thenReturn(first);
        when(factory.get(b)).thenReturn(second);
        assertSame(a, balancer.next());
        SortedMap<MockDatabase, R> result = strategy.invoke(factory, operation);
        verify(cluster).deactivate(failed, null);
        assertFalse(balancer.contains(failed));
        assertEquals(1, result.size());
        assertEquals(balancer, result.keySet());
    }

    @Test public void isolationReadFallsThroughToHealthyConnection() throws SQLException {
        Connection bad = mock(Connection.class), good = mock(Connection.class);
        when(bad.getTransactionIsolation()).thenThrow(new SQLException("session closed", "90067", 90067));
        when(good.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        reproduce(InvocationStrategies.INVOKE_ON_ANY, bad, good, (db, c) -> c.getTransactionIsolation(), a);
        verify(good).getTransactionIsolation();
    }

    @Test public void validationRetriesOnAnotherDatabase() throws SQLException {
        Connection bad = mock(Connection.class), good = mock(Connection.class);
        when(bad.isValid(1)).thenThrow(new SQLException("session closed", "90067", 90067));
        when(good.isValid(1)).thenReturn(true);
        reproduce(InvocationStrategies.INVOKE_ON_NEXT, bad, good, (db, c) -> c.isValid(1), a);
        verify(good).isValid(1);
    }

    @Test public void timeoutSetterDropsSessionFailure() throws SQLException {
        timeoutSetter(90067);
    }

    @Test public void timeoutSetterDropsClosedStatementEvenWithoutFailureCode() throws SQLException {
        assertFalse(new SQLExceptionFactory().indicatesFailure(
            new SQLException("object closed", "90007", 90007), new H2Dialect()));
        timeoutSetter(90007);
    }

    private void timeoutSetter(int code) throws SQLException {
        Statement good = mock(Statement.class), bad = mock(Statement.class);
        doThrow(new SQLException("closed", Integer.toString(code), code)).when(bad).setQueryTimeout(3);
        reproduce(InvocationStrategies.INVOKE_ON_EXISTING, good, bad, (db, s) -> {
            s.setQueryTimeout(3);
            return null;
        }, b);
        verify(good).setQueryTimeout(3);
    }
}
