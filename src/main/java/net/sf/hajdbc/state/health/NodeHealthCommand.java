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
package net.sf.hajdbc.state.health;

import net.sf.hajdbc.Database;
import net.sf.hajdbc.distributed.Command;
import net.sf.hajdbc.state.distributed.StateCommandContext;
import net.sf.hajdbc.state.distributed.NodeState;

public class NodeHealthCommand<Z, D extends Database<Z>> implements Command<NodeHealth, StateCommandContext<Z, D>>
{
	private static final long serialVersionUID = 1L;
	// 旧命令没有该字段，反序列化时为 false。不能用编译期常量代替实例字段。
	private boolean understandsRecoveryEligibility = true;
	private boolean coldConflict;
	private transient boolean recoveryProbe;

	/** 只读恢复复核不能排在等待 RESTORE 完成的普通消息之后。 */
	public static <Z, D extends Database<Z>> NodeHealthCommand<Z, D> recoveryProbe() {
		NodeHealthCommand<Z, D> command = new NodeHealthCommand<>();
		command.recoveryProbe = true;
		return command;
	}

	@Override public boolean isOutOfBand() { return recoveryProbe && !coldConflict; }

	public NodeHealthCommand() {}

	NodeHealthCommand(boolean coldConflict) {
		this.coldConflict = coldConflict;
	}


	@Override
	public NodeHealth execute(StateCommandContext<Z, D> context) {
		ClusterHealth health = context.getHealth();
		if(health!=null){
			if (coldConflict && health instanceof ClusterHealthImpl)
				((ClusterHealthImpl) health).recordColdConflict();
			NodeHealth snapshot = health.getNodeHealth();
			// 3.6.x 只排除 offline，否则会在锁通道收敛前持本地写锁等待远端。
			if (!understandsRecoveryEligibility && snapshot != null && snapshot.getState() == NodeState.ready
					&& !snapshot.isRecoveryEligible()) {
				snapshot.setState(NodeState.offline);
			}
			return snapshot;
		}
		return null;
	}
}
