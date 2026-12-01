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

import org.eclipse.rdf4j.collection.factory.api.CollectionFactory;
import org.eclipse.rdf4j.common.iteration.AbstractCloseableIteration;
import org.eclipse.rdf4j.common.iteration.CloseableIteration;
import org.eclipse.rdf4j.common.iteration.EmptyIteration;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.Dataset;
import org.eclipse.rdf4j.query.algebra.Filter;
import org.eclipse.rdf4j.query.algebra.Join;
import org.eclipse.rdf4j.query.algebra.LeftJoin;
import org.eclipse.rdf4j.query.algebra.StatementPattern;
import org.eclipse.rdf4j.query.algebra.TupleExpr;
import org.eclipse.rdf4j.query.algebra.UnaryTupleOperator;
import org.eclipse.rdf4j.query.algebra.Union;
import org.eclipse.rdf4j.query.algebra.evaluation.EvaluationStrategy;
import org.eclipse.rdf4j.query.algebra.evaluation.QueryEvaluationStep;
import org.eclipse.rdf4j.query.algebra.evaluation.TripleSource;
import org.eclipse.rdf4j.query.algebra.evaluation.federation.FederatedServiceResolver;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.DefaultEvaluationStrategy;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.DefaultEvaluationStrategyFactory;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.EvaluationStatistics;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.QueryEvaluationContext;
import org.eclipse.rdf4j.query.algebra.helpers.TupleExprs;

import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Creates evaluation strategies that count the solutions of a query against the {@link QueryBudget} bound to
 * {@link QueryBudget#CURRENT} when the strategy is created, which happens once per evaluation. Without a bound budget
 * a strategy evaluates as the store's default one does, so the store's own bookkeeping queries are not limited.
 */
final class BoundedEvaluationStrategyFactory extends DefaultEvaluationStrategyFactory {

	private Supplier<CollectionFactory> collectionFactory;

	@Override
	public void setCollectionFactory(Supplier<CollectionFactory> collectionFactory) {
		super.setCollectionFactory(collectionFactory);
		this.collectionFactory = collectionFactory;
	}

	/** Configures the strategy as {@link DefaultEvaluationStrategyFactory} does (RDF4J 6.1). */
	@Override
	public EvaluationStrategy createEvaluationStrategy(Dataset dataset, TripleSource tripleSource,
			EvaluationStatistics evaluationStatistics) {
		QueryBudget budget = QueryBudget.CURRENT.isBound() ? QueryBudget.CURRENT.get() : null;
		DefaultEvaluationStrategy strategy = new BoundedEvaluationStrategy(tripleSource, dataset,
				getFederatedServiceResolver(), getQuerySolutionCacheThreshold(), evaluationStatistics,
				isTrackResultSize(), budget);
		getOptimizerPipeline().ifPresent(strategy::setOptimizerPipeline);
		strategy.setCollectionFactory(collectionFactory);
		return strategy;
	}

	private static final class BoundedEvaluationStrategy extends DefaultEvaluationStrategy {

		private final QueryBudget budget;

		BoundedEvaluationStrategy(TripleSource tripleSource, Dataset dataset, FederatedServiceResolver serviceResolver,
				long iterationCacheSyncThreshold, EvaluationStatistics evaluationStatistics, boolean trackResultSize,
				QueryBudget budget) {
			super(tripleSource, dataset, serviceResolver, iterationCacheSyncThreshold, evaluationStatistics,
					trackResultSize);
			this.budget = budget;
		}

		/**
		 * Counts each solution where an operator produces it: a join at any level, OPTIONAL, UNION, MINUS, a property
		 * path, VALUES or a triple pattern, in subqueries too, as each is compiled through this method. An operator
		 * with one operand (projection, BIND, FILTER, ORDER BY, GROUP BY, DISTINCT, LIMIT) adds no count; what it
		 * reads from its operand is counted. Solutions an operator passes on unchanged are not counted twice: those of
		 * an operand of UNION and of the left side of OPTIONAL. Both sides of MINUS and the right side of OPTIONAL are
		 * counted, so a matched OPTIONAL counts twice. A triple pattern joined row by row is not counted: the join
		 * chooses how to evaluate by the type of its operands' steps, and counts what it produces. EXISTS asks only
		 * whether its pattern has a solution, so the outermost operator of that pattern is not counted.
		 *
		 * <p>Under the context-graph rewrite, a triple pattern and the FILTERs the rewrite puts around it are one
		 * operand, and the pattern counts only the statements it reads from context graphs, so a statement counts
		 * once per context that holds it, as on the endpoint of one context. Such a pattern whose graph is already
		 * bound to a graph that is not a context graph reads nothing, as the rewrite's FILTER would drop it all.
		 */
		@Override
		public QueryEvaluationStep precompile(TupleExpr expr, QueryEvaluationContext context) {
			QueryEvaluationStep step = super.precompile(expr, context);
			if (budget == null) {
				return step;
			}
			String graph = expr instanceof StatementPattern pattern && budget.restricts(pattern.getContextVar())
					? pattern.getContextVar().getName() : null;
			if (graph != null) {
				QueryEvaluationStep read = step;
				step = bindings -> {
					Value bound = bindings.getValue(graph);
					return bound != null && !budget.isContextGraph(bound) ? new EmptyIteration<>()
							: read.evaluate(bindings);
				};
			}
			if (expr instanceof UnaryTupleOperator || passesThrough(expr) || isJoinedRowByRow(expr)) {
				return step;
			}
			Predicate<BindingSet> counted = graph == null ? _ -> true
					: solution -> budget.isContextGraph(solution.getValue(graph));
			return QueryEvaluationStep.wrap(step, solutions -> new CountingIteration(solutions, budget, counted));
		}

		/**
		 * An operand whose solutions its parent emits unchanged, as it reads them. OPTIONAL streams its left side also
		 * when it holds its right side in memory, as it does for a subquery there.
		 */
		private boolean passesThrough(TupleExpr expr) {
			TupleExpr operand = operand(expr);
			return switch (operand.getParentNode()) {
				case Union _ -> true;
				case LeftJoin optional -> optional.getLeftArg() == operand;
				case null, default -> false;
			};
		}

		/**
		 * A triple pattern that is an operand of a join RDF4J evaluates row by row. A join whose right operand is a
		 * scope change, such as a nested group, or contains a subquery is a hash join, which evaluates each operand
		 * on its own and holds the smaller one in memory.
		 */
		private boolean isJoinedRowByRow(TupleExpr expr) {
			return expr instanceof StatementPattern && operand(expr).getParentNode() instanceof Join join
					&& !TupleExprs.isVariableScopeChange(join.getRightArg())
					&& !TupleExprs.containsSubquery(join.getRightArg());
		}

		/**
		 * What stands for {@code expr} in its parent: for a triple pattern the rewrite restricted, the topmost of the
		 * FILTERs the context-graph rewrite put around it. Any other FILTER can drop what the pattern reads, so it
		 * ends the operand and the pattern is counted.
		 */
		private TupleExpr operand(TupleExpr expr) {
			if (!(expr instanceof StatementPattern pattern) || !budget.restricts(pattern.getContextVar())) {
				return expr;
			}
			TupleExpr operand = pattern;
			while (operand.getParentNode() instanceof Filter filter
					&& budget.isContextGraphCondition(filter.getCondition(), pattern.getContextVar())) {
				operand = filter;
			}
			return operand;
		}
	}

	private static final class CountingIteration extends AbstractCloseableIteration<BindingSet> {

		private final CloseableIteration<BindingSet> solutions;

		private final QueryBudget budget;

		private final Predicate<BindingSet> counted;

		CountingIteration(CloseableIteration<BindingSet> solutions, QueryBudget budget, Predicate<BindingSet> counted) {
			this.solutions = solutions;
			this.budget = budget;
			this.counted = counted;
		}

		@Override
		public boolean hasNext() {
			return !isClosed() && solutions.hasNext();
		}

		@Override
		public BindingSet next() {
			BindingSet next = solutions.next();
			if (counted.test(next)) {
				budget.count();
			} else {
				budget.tick();
			}
			return next;
		}

		@Override
		public void remove() {
			solutions.remove();
		}

		@Override
		protected void handleClose() {
			solutions.close();
		}
	}
}
