/*
 * Copyright (c) 2007-2026 MetaSolutions AB
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.entrystore.rest.springboot.service;

import org.eclipse.rdf4j.query.QueryInterruptedException;
import org.entrystore.rest.springboot.service.QueryBudget.SolutionLimitExceededException;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertThrows;

class QueryBudgetTest {

	@Test
	void count_oneSolutionMoreThanTheMaximum_stopsTheQuery() {
		QueryBudget budget = new QueryBudget(3, System.nanoTime() + TimeUnit.HOURS.toNanos(1), null, false);
		budget.count();
		budget.count();
		budget.count();

		assertThrows(SolutionLimitExceededException.class, budget::count);
	}

	@Test
	void count_interruptedThread_stopsTheQueryBeforeItsDeadline() {
		QueryBudget budget = new QueryBudget(1_000_000, System.nanoTime() + TimeUnit.HOURS.toNanos(1), null, false);
		Thread.currentThread().interrupt();
		try {
			assertThrows(QueryInterruptedException.class, () -> {
				for (int i = 0; i < QueryBudget.DEADLINE_CHECK_INTERVAL; i++) {
					budget.count();
				}
			});
		} finally {
			Thread.interrupted();
		}
	}

	@Test
	void tick_pastTheDeadline_stopsTheQuery() {
		QueryBudget budget = new QueryBudget(1, System.nanoTime() - 1, null, false);

		assertThrows(QueryInterruptedException.class, () -> {
			for (int i = 0; i < QueryBudget.DEADLINE_CHECK_INTERVAL; i++) {
				budget.tick();
			}
		});
	}
}
