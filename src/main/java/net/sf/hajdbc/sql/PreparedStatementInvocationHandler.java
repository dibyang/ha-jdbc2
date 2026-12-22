/*
 * HA-JDBC: High-Availability JDBC
 * Copyright (C) 2012  Paul Ferraro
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

import java.lang.reflect.Method;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Set;

import net.sf.hajdbc.Database;
import net.sf.hajdbc.invocation.InvocationStrategy;
import net.sf.hajdbc.util.reflect.Methods;

/**
 * @author Paul Ferraro
 * @param <D> 
 */
public class PreparedStatementInvocationHandler<Z, D extends Database<Z>> extends AbstractPreparedStatementInvocationHandler<Z, D, PreparedStatement, PreparedStatementProxyFactory<Z, D>>
{
	private static final Set<Method> setMethods = Methods.findMethods(PreparedStatement.class, "set\\w+");
	
	public PreparedStatementInvocationHandler(PreparedStatementProxyFactory<Z, D> proxyFactory)
	{
		super(PreparedStatement.class, proxyFactory, setMethods);
	}

	/** 池会反复使用相同的校验语句，每次设置超时都必须检查全部分支。 */
	@Override
	protected InvocationStrategy getInvocationStrategy(PreparedStatement statement, Method method, Object... parameters) throws SQLException
	{
		if (this.getProxyFactory().h2Validation && method.getName().equals("setQueryTimeout"))
		{
			return H2ValidationStrategy.TIMEOUT;
		}
		if (this.getProxyFactory().h2Validation && method.getName().equals("close")) return H2ValidationStrategy.CLOSE;
		if (this.getProxyFactory().h2Validation && method.getName().equals("executeQuery") && method.getParameterCount() == 0)
		{
			return H2ValidationStrategy.query(this.getProxyFactory());
		}
		return super.getInvocationStrategy(statement, method, parameters);
	}
}
