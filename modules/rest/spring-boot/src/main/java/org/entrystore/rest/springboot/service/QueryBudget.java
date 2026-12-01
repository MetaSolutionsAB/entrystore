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

import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.query.QueryEvaluationException;
import org.eclipse.rdf4j.query.QueryInterruptedException;
import org.eclipse.rdf4j.query.algebra.ValueExpr;
import org.eclipse.rdf4j.query.algebra.Var;

/**
 * The limits of one public SPARQL query evaluation: how many solutions it may produce, as
 * {@link BoundedEvaluationStrategyFactory} counts them, and when it must have ended. That factory counts against the
 * budget bound to {@link #CURRENT} when the query's evaluation strategy is created. A query is evaluated on one
 * thread, so the count is not synchronised; RDF4J may sort on several threads, which is why
 * {@link SparqlQueryShapeGuard} refuses EXISTS, the only expression that evaluates patterns, in ORDER BY.
 */
final class QueryBudget {

	static final ScopedValue<QueryBudget> CURRENT = ScopedValue.newInstance();

	/** Solutions between two checks of the clock and the interrupt flag. */
	static final int DEADLINE_CHECK_INTERVAL = 1024;

	private final long maxSolutions;

	private final long deadlineNanos;

	private final String contextGraphPrefix;

	private final boolean graphPatternsRestricted;

	private long solutions;

	private long uncounted;

	/**
	 * @param maxSolutions            the solutions the query may produce, as the factory counts them
	 * @param deadlineNanos           the {@link System#nanoTime()} by which the query must have ended
	 * @param contextGraphPrefix      the prefix {@link ContextGraphRewriter} restricted the query with, or
	 *                                {@code null} if it did not rewrite the query
	 * @param graphPatternsRestricted whether the rewrite restricted the patterns inside GRAPH too
	 */
	QueryBudget(long maxSolutions, long deadlineNanos, String contextGraphPrefix, boolean graphPatternsRestricted) {
		this.maxSolutions = maxSolutions;
		this.deadlineNanos = deadlineNanos;
		this.contextGraphPrefix = contextGraphPrefix;
		this.graphPatternsRestricted = graphPatternsRestricted;
	}

	/** Whether {@code condition} is the context-graph rewrite's condition on {@code graph}, or part of it. */
	boolean isContextGraphCondition(ValueExpr condition, Var graph) {
		return contextGraphPrefix != null && graph != null
				&& ContextGraphRewriter.isContextGraphCondition(condition, graph, contextGraphPrefix);
	}

	/**
	 * Whether the rewrite keeps only the context-graph statements of a pattern whose graph is {@code graph}: a
	 * variable the rewrite added, or, if it restricted GRAPH too, any graph variable.
	 */
	boolean restricts(Var graph) {
		return contextGraphPrefix != null && graph != null && !graph.hasValue()
				&& (graphPatternsRestricted || ContextGraphRewriter.isHelperGraphVar(graph));
	}

	/** Whether {@code graph}, the graph a pattern read a statement from, is a context graph. */
	boolean isContextGraph(Value graph) {
		return ContextGraphRewriter.isContextGraph(graph, contextGraphPrefix);
	}

	/**
	 * Counts one solution of an operator.
	 *
	 * @throws SolutionLimitExceededException when the solutions exceed the maximum
	 * @throws QueryInterruptedException      when the deadline has passed or the thread is interrupted; checked every
	 *                                        {@value #DEADLINE_CHECK_INTERVAL} solutions, so that an operator that
	 *                                        collects its input before it returns a solution stops in time
	 */
	void count() {
		solutions++;
		if (solutions > maxSolutions) {
			throw new SolutionLimitExceededException();
		}
		if (solutions % DEADLINE_CHECK_INTERVAL == 0) {
			checkDeadline();
		}
	}

	/**
	 * Notes a statement a pattern read but does not count, such as an entry graph's copy, so that the deadline is
	 * checked also while a query reads only such statements.
	 *
	 * @throws QueryInterruptedException as {@link #count()}, every {@value #DEADLINE_CHECK_INTERVAL} statements
	 */
	void tick() {
		uncounted++;
		if (uncounted % DEADLINE_CHECK_INTERVAL == 0) {
			checkDeadline();
		}
	}

	private void checkDeadline() {
		if (System.nanoTime() - deadlineNanos > 0) {
			throw new QueryInterruptedException("SPARQL query exceeded its maximum execution time");
		}
		if (Thread.currentThread().isInterrupted()) {
			throw new QueryInterruptedException("SPARQL query was interrupted");
		}
	}

	long solutions() {
		return solutions;
	}

	/** Has no stack trace: it marks a query over its limit, and the caller maps it to a client error. */
	static final class SolutionLimitExceededException extends QueryEvaluationException {
		SolutionLimitExceededException() {
			super("SPARQL query exceeds the maximum number of intermediate solutions");
		}

		@Override
		public synchronized Throwable fillInStackTrace() {
			return this;
		}
	}
}
