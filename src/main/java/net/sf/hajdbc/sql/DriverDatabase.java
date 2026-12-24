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

import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;
import java.util.Properties;

import javax.xml.bind.annotation.XmlType;

import net.sf.hajdbc.Messages;
import net.sf.hajdbc.management.Description;
import net.sf.hajdbc.management.MBean;
import net.sf.hajdbc.management.ManagedAttribute;

/**
 * @author  Paul Ferraro
 * @version $Revision: 1948 $
 * @since   1.0
 */
@MBean
@Description("Database accessed via DriverManager")
@XmlType(name = "database")
public class DriverDatabase extends AbstractDatabase<Driver>
{
	// 3.6.70、3.7.4 已部署的默认序列化编号。会话保护只属于本次启动。
	private static final long serialVersionUID = 2680421589104737832L;
	private static final String USER = "user"; //$NON-NLS-1$
	private static final String PASSWORD = "password"; //$NON-NLS-1$
	private transient volatile boolean protectedH2Pair;

	/** 每次启动按实际集群配置设置，不写回数据库配置或 JDBC URL。 */
	void setProtectedH2Pair(boolean enabled)
	{
		this.protectedH2Pair = enabled;
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.sql.AbstractDatabase#setLocation(java.lang.String)
	 */
	@ManagedAttribute
	@Description("JDBC url")
	@Override
	public void setLocation(String location)
	{
		getDriver(location);

		super.setLocation(location);
	}
	
	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.Database#connect(java.lang.Object, java.lang.String)
	 */
	@Override
	public Connection connect(Driver driver, String password) throws SQLException
	{
		Properties properties = new Properties();
		
		for (Map.Entry<String, String> entry: this.getProperties().entrySet())
		{
			properties.setProperty(entry.getKey(), entry.getValue());
		}
		
		if (this.requiresAuthentication())
		{
			properties.setProperty(USER, this.getUser());
			if (password != null)
			{
				properties.setProperty(PASSWORD, password);
			}
		}
		
		return connectPhysical(driver, properties);
	}

	/** 双机恢复会驱逐旧会话，不能让 H2 在 TCP 断开后以新会话重放旧语句。 */
	Connection connectPhysical(Driver driver, Properties properties) throws SQLException
	{
		String url = getLocation();
		if (protectedH2Pair && (url.startsWith("jdbc:h2:tcp:") || url.startsWith("jdbc:h2:ssl:")))
		{
			// H2 的 AUTO_SERVER 也会隐式启用重连。与持久恢复入口一样拒绝有歧义的转义分号。
			if (url.contains("\\;")) throw new SQLException("Ambiguous H2 recovery URL");
			url = url.replaceAll("(?i);AUTO_(?:RECONNECT|SERVER)=[^;]*", "");
			// 两个分支可能共用调用方的 Properties，不能就地修改。
			properties = properties == null ? new Properties() : (Properties) properties.clone();
			properties.keySet().removeIf(key -> "AUTO_RECONNECT".equalsIgnoreCase(key.toString())
				|| "AUTO_SERVER".equalsIgnoreCase(key.toString()));
			properties.setProperty("AUTO_RECONNECT", "FALSE");
			properties.setProperty("AUTO_SERVER", "FALSE");
		}
		return driver.connect(url, properties);
	}

	/**
	 * @see net.sf.hajdbc.Database#getConnectionSource()
	 */
	@Override
	public Driver getConnectionSource()
	{
		return getDriver(this.getLocation());
	}

	public String parseVendor()
	{
		String url = this.getLocation();
		return url.substring(5, url.indexOf(":", 5));
	}

	private static Driver getDriver(String url)
	{
		try
		{
			return DriverManager.getDriver(url);
		}
		catch (SQLException e)
		{
			throw new IllegalArgumentException(Messages.JDBC_URL_REJECTED.getMessage(url), e);
		}
	}
}
