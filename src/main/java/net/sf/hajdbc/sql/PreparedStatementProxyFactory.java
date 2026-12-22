/*
 * HA-JDBC: High-Availability JDBC
 * Copyright (C) 2013  Paul Ferraro
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package net.sf.hajdbc.sql;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.Lock;

import net.sf.hajdbc.Database;
import net.sf.hajdbc.invocation.Invoker;
import net.sf.hajdbc.invocation.SimpleInvoker;
import net.sf.hajdbc.util.reflect.Proxies;

/**
 * 
 * @author Paul Ferraro
 */
public class PreparedStatementProxyFactory<Z, D extends Database<Z>> extends AbstractPreparedStatementProxyFactory<Z, D, PreparedStatement>
{
	final boolean h2Validation;
	final boolean singleCreateTable;

	protected PreparedStatementProxyFactory(Connection parent, ProxyFactory<Z, D, Connection, SQLException> parentFactory, Invoker<Z, D, Connection, PreparedStatement, SQLException> invoker, Map<D, PreparedStatement> map, TransactionContext<Z, D> context, List<Lock> locks, boolean selectForUpdate)
	{
		super(parent, parentFactory, invoker, map, context, locks, selectForUpdate);
		// 只保留语句来源标记，不把单次校验结果带入下一次借还。
		SimpleInvoker<?, ?, ?, ?, ?> prepare = invoker instanceof SimpleInvoker ? (SimpleInvoker<?, ?, ?, ?, ?>) invoker : null;
		this.h2Validation = prepare != null && H2ValidationStrategy.matches(parentFactory, prepare.getMethod(), prepare.getParameters());
		Object[] args = prepare == null ? null : prepare.getParameters();
		String sql = args != null && args.length > 0 && args[0] instanceof String ? (String) args[0] : "";
		String prefix = "CREATE TABLE IF NOT EXISTS ";
		this.singleCreateTable = sql.regionMatches(true, 0, prefix, 0, prefix.length()) && sql.indexOf(';') < 0;
	}

	@Override
	public PreparedStatement createProxy()
	{
		return Proxies.createProxy(PreparedStatement.class, new PreparedStatementInvocationHandler<Z, D>(this));
	}
}
