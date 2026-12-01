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

import org.eclipse.rdf4j.query.algebra.AggregateOperator;
import org.eclipse.rdf4j.query.algebra.ArbitraryLengthPath;
import org.eclipse.rdf4j.query.algebra.BindingSetAssignment;
import org.eclipse.rdf4j.query.algebra.Difference;
import org.eclipse.rdf4j.query.algebra.Exists;
import org.eclipse.rdf4j.query.algebra.Extension;
import org.eclipse.rdf4j.query.algebra.ExtensionElem;
import org.eclipse.rdf4j.query.algebra.Filter;
import org.eclipse.rdf4j.query.algebra.Group;
import org.eclipse.rdf4j.query.algebra.Join;
import org.eclipse.rdf4j.query.algebra.LeftJoin;
import org.eclipse.rdf4j.query.algebra.OrderElem;
import org.eclipse.rdf4j.query.algebra.Projection;
import org.eclipse.rdf4j.query.algebra.ProjectionElem;
import org.eclipse.rdf4j.query.algebra.QueryModelNode;
import org.eclipse.rdf4j.query.algebra.SingletonSet;
import org.eclipse.rdf4j.query.algebra.StatementPattern;
import org.eclipse.rdf4j.query.algebra.TupleExpr;
import org.eclipse.rdf4j.query.algebra.UnaryTupleOperator;
import org.eclipse.rdf4j.query.algebra.Union;
import org.eclipse.rdf4j.query.algebra.Var;
import org.eclipse.rdf4j.query.algebra.helpers.AbstractQueryModelVisitor;
import org.eclipse.rdf4j.query.algebra.helpers.TupleExprs;
import org.eclipse.rdf4j.query.algebra.helpers.collectors.VarNameCollector;
import org.entrystore.rest.springboot.model.exception.BadRequestException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Refuses a public SPARQL query whose shape exceeds the configured limits, before it is evaluated: the number of
 * triple patterns, of transitive property paths ({@code p+}, {@code p*}), and of OPTIONAL, BIND, FILTER, UNION, MINUS,
 * VALUES and SELECT clauses, the query's own SELECT included, four for each triple pattern allowed; EXISTS in an ORDER
 * BY expression, which RDF4J may evaluate on several sorting threads, while the solution count of {@link QueryBudget}
 * is kept on one; and, if enabled, patterns that are joined without a shared variable. The caps are checked first, in
 * one pass, so that the connection analysis, which visits a subtree once for each enclosing operator, only sees a query
 * of bounded size.
 *
 * <p>Joined patterns must be connected through shared variables that every solution of each binds, from its patterns,
 * VALUES, or a BIND or subquery projection computed from a variable: the operands of a group, the patterns of a
 * sequence path included, form one component. An OPTIONAL shares a variable with what it extends, which may be one an
 * earlier OPTIONAL binds. Inside EXISTS, an aggregate and the right side of OPTIONAL, which RDF4J evaluates per
 * solution of the enclosing pattern, the variables that solution may bind connect as well. An operand that yields few
 * solutions need not be connected, but connects the operands it shares variables with: a VALUES block, a subquery
 * that aggregates without GROUP BY, a BIND without patterns, a triple pattern with a constant subject, and an OPTIONAL
 * of such operands.
 */
@Component
public class SparqlQueryShapeGuard {

	private static final int CLAUSES_PER_TRIPLE_PATTERN = 4;

	private final int maxTriplePatterns;

	private final int maxPathClosures;

	private final long maxClauses;

	private final boolean rejectCrossProducts;

	public SparqlQueryShapeGuard(
			@Value("${entrystore.repository.public.sparql.max-triple-patterns:50}") int maxTriplePatterns,
			@Value("${entrystore.repository.public.sparql.max-path-closures:4}") int maxPathClosures,
			@Value("${entrystore.repository.public.sparql.reject-cross-products:false}") boolean rejectCrossProducts) {
		if (maxTriplePatterns <= 0) {
			throw new IllegalStateException(
					"entrystore.repository.public.sparql.max-triple-patterns must be > 0, was " + maxTriplePatterns);
		}
		if (maxPathClosures <= 0) {
			throw new IllegalStateException(
					"entrystore.repository.public.sparql.max-path-closures must be > 0, was " + maxPathClosures);
		}
		this.maxTriplePatterns = maxTriplePatterns;
		this.maxPathClosures = maxPathClosures;
		this.maxClauses = (long) CLAUSES_PER_TRIPLE_PATTERN * maxTriplePatterns;
		this.rejectCrossProducts = rejectCrossProducts;
	}

	/**
	 * Checks the algebra of a parsed query, subqueries and EXISTS included.
	 *
	 * @throws BadRequestException when the query exceeds a limit
	 */
	void check(TupleExpr expr) {
		ShapeCounter shape = new ShapeCounter();
		expr.visit(shape);
		if (shape.triplePatterns > maxTriplePatterns) {
			throw new BadRequestException("SPARQL query has more than " + maxTriplePatterns + " triple patterns");
		}
		if (shape.pathClosures > maxPathClosures) {
			throw new BadRequestException(
					"SPARQL query has more than " + maxPathClosures + " transitive property paths");
		}
		if (shape.clauses > maxClauses) {
			throw new BadRequestException("SPARQL query has more than " + maxClauses
					+ " OPTIONAL, BIND, FILTER, UNION, MINUS, VALUES and SELECT clauses");
		}
		if (shape.existsInOrderBy) {
			throw new BadRequestException("SPARQL query uses EXISTS in ORDER BY");
		}
		if (rejectCrossProducts) {
			ConnectionVisitor connection = new ConnectionVisitor();
			expr.visit(connection);
			if (connection.unconnectedJoin) {
				throw new BadRequestException("SPARQL query joins patterns that share no variable");
			}
		}
	}

	/** Visits what RDF4J evaluates, so not the copy of an aggregate that the extension above its group holds. */
	private abstract static class EvaluatedPartsVisitor extends AbstractQueryModelVisitor<RuntimeException> {

		@Override
		public void meet(ExtensionElem node) {
			if (!(node.getExpr() instanceof AggregateOperator)) {
				super.meet(node);
			}
		}
	}

	private static final class ShapeCounter extends EvaluatedPartsVisitor {

		int triplePatterns;

		int pathClosures;

		int clauses;

		boolean existsInOrderBy;

		private int orderElemDepth;

		@Override
		protected void meetNode(QueryModelNode node) {
			switch (node) {
				case StatementPattern _ -> triplePatterns++;
				case ArbitraryLengthPath _ -> pathClosures++;
				case LeftJoin _, Extension _, Filter _, Union _, Difference _, BindingSetAssignment _, Projection _ ->
						clauses++;
				case Exists _ -> existsInOrderBy |= orderElemDepth > 0;
				default -> {
				}
			}
			super.meetNode(node);
		}

		@Override
		public void meet(OrderElem node) {
			orderElemDepth++;
			super.meet(node);
			orderElemDepth--;
		}
	}

	private static final class ConnectionVisitor extends EvaluatedPartsVisitor {

		boolean unconnectedJoin;

		/** The variables an enclosing solution may bind before the visited part is evaluated. */
		private Set<String> outer = Set.of();

		@Override
		public void meet(Join node) {
			if (!(node.getParentNode() instanceof Join) && !connected(operands(node), outer)) {
				unconnectedJoin = true;
			}
			super.meet(node);
		}

		/**
		 * A required pattern after an OPTIONAL connects only through variables every solution binds, but RDF4J
		 * evaluates the right side of OPTIONAL per left solution, so a variable an earlier OPTIONAL binds connects it.
		 */
		@Override
		public void meet(LeftJoin node) {
			TupleExpr left = node.getLeftArg();
			TupleExpr right = node.getRightArg();
			Set<String> leftVariables = mayBind(left);
			if (!yieldsFewSolutions(left) && !yieldsFewSolutions(right)
					&& Collections.disjoint(union(leftVariables, outer), variables(right))) {
				unconnectedJoin = true;
			}
			left.visit(this);
			// RDF4J evaluates the right side once per left solution, unless it contains a subquery.
			within(TupleExprs.containsSubquery(right) ? Set.of() : leftVariables, () -> right.visit(this));
			if (node.hasCondition()) {
				within(union(leftVariables, variables(right)), () -> node.getCondition().visit(this));
			}
		}

		/** RDF4J evaluates an aggregate per solution of the group's operand. */
		@Override
		public void meet(Group node) {
			node.getArg().visit(this);
			within(mayBind(node.getArg()), () -> node.getGroupElements().forEach(element -> element.visit(this)));
		}

		/** RDF4J evaluates EXISTS in a condition per solution of the filtered operand. */
		@Override
		public void meet(Filter node) {
			node.getArg().visit(this);
			within(mayBind(node.getArg()), () -> node.getCondition().visit(this));
		}

		/** RDF4J evaluates EXISTS in a BIND per solution of the extended operand. */
		@Override
		public void meet(Extension node) {
			node.getArg().visit(this);
			within(mayBind(node.getArg()), () -> node.getElements().forEach(element -> element.visit(this)));
		}

		/** A subquery is evaluated on its own. */
		@Override
		public void meet(Projection node) {
			withOuter(Set.of(), () -> super.meet(node));
		}

		private void within(Set<String> bound, Runnable visit) {
			withOuter(union(outer, bound), visit);
		}

		private void withOuter(Set<String> variables, Runnable visit) {
			Set<String> enclosing = outer;
			outer = variables;
			try {
				visit.run();
			} finally {
				outer = enclosing;
			}
		}
	}

	/** The operands of a tree of joins, which the parser builds for a group and a sequence path. */
	private static List<TupleExpr> operands(Join join) {
		List<TupleExpr> operands = new ArrayList<>();
		Deque<Join> pending = new ArrayDeque<>(List.of(join));
		while (!pending.isEmpty()) {
			Join node = pending.pop();
			for (TupleExpr arg : List.of(node.getLeftArg(), node.getRightArg())) {
				if (arg instanceof Join nested) {
					pending.push(nested);
				} else {
					operands.add(arg);
				}
			}
		}
		return operands;
	}

	/**
	 * Whether the operands that yield more than a few solutions are all reachable from each other, or from the
	 * variables an enclosing solution binds.
	 */
	private static boolean connected(List<TupleExpr> operands, Set<String> outer) {
		List<Set<String>> variables = operands.stream().map(SparqlQueryShapeGuard::variables).toList();
		boolean[] reached = new boolean[operands.size()];
		Deque<Integer> pending = new ArrayDeque<>();
		for (int i = 0; i < operands.size(); i++) {
			if (!Collections.disjoint(variables.get(i), outer)) {
				reached[i] = true;
				pending.push(i);
			}
		}
		if (pending.isEmpty()) {
			for (int i = 0; i < operands.size(); i++) {
				if (!yieldsFewSolutions(operands.get(i))) {
					reached[i] = true;
					pending.push(i);
					break;
				}
			}
		}
		while (!pending.isEmpty()) {
			int current = pending.pop();
			for (int i = 0; i < operands.size(); i++) {
				if (!reached[i] && !Collections.disjoint(variables.get(current), variables.get(i))) {
					reached[i] = true;
					pending.push(i);
				}
			}
		}
		for (int i = 0; i < operands.size(); i++) {
			if (!reached[i] && !yieldsFewSolutions(operands.get(i))) {
				return false;
			}
		}
		return true;
	}

	/**
	 * The variables that every solution of an operand binds from its patterns or VALUES, or computes from a variable.
	 * A variable that may stay unbound (OPTIONAL, one branch of a UNION, a projected variable the subquery does not
	 * bind) or that BIND sets to a constant restricts nothing, and RDF4J counts the constants of a triple pattern among
	 * its binding names.
	 */
	private static Set<String> variables(TupleExpr operand) {
		return variables(operand, operand.getAssuredBindingNames());
	}

	/** As {@link #variables(TupleExpr)}, also those that only some solutions bind, such as an OPTIONAL's. */
	private static Set<String> mayBind(TupleExpr operand) {
		return variables(operand, operand.getBindingNames());
	}

	private static Set<String> variables(TupleExpr operand, Set<String> bound) {
		Set<String> variables = new HashSet<>();
		operand.visit(new AbstractQueryModelVisitor<RuntimeException>() {
			@Override
			public void meet(Var node) {
				if (!node.hasValue()) {
					variables.add(node.getName());
				}
			}

			@Override
			public void meet(BindingSetAssignment node) {
				variables.addAll(node.getBindingNames());
			}
		});
		variables.retainAll(bound);
		// A BIND target is not among RDF4J's assured binding names, and a projection alias is not a variable below it.
		Set<String> computed = computed(operand);
		computed.retainAll(operand.getBindingNames());
		variables.addAll(computed);
		return variables;
	}

	/**
	 * The names BIND or a subquery's SELECT computes from a variable or renames, on the parts of {@code expr} every
	 * solution passes through: not the right side of OPTIONAL, nor a branch of UNION.
	 */
	private static Set<String> computed(TupleExpr expr) {
		Set<String> computed = new HashSet<>();
		switch (expr) {
			case Extension extension -> {
				computed.addAll(computed(extension.getArg()));
				extension.getElements().stream()
						.filter(element -> !VarNameCollector.process(element.getExpr()).isEmpty())
						.forEach(element -> computed.add(element.getName()));
			}
			case Projection projection -> {
				Set<String> available = computed(projection.getArg());
				computed.addAll(available);
				available.addAll(projection.getArg().getAssuredBindingNames());
				for (ProjectionElem element : projection.getProjectionElemList().getElements()) {
					if (available.contains(element.getName())) {
						element.getProjectionAlias().ifPresent(computed::add);
					}
				}
			}
			case UnaryTupleOperator unary -> computed.addAll(computed(unary.getArg()));
			case Join join -> {
				computed.addAll(computed(join.getLeftArg()));
				computed.addAll(computed(join.getRightArg()));
			}
			case LeftJoin optional -> computed.addAll(computed(optional.getLeftArg()));
			default -> {
			}
		}
		return computed;
	}

	private static Set<String> union(Set<String> first, Set<String> second) {
		Set<String> union = new HashSet<>(first);
		union.addAll(second);
		return union;
	}

	private static boolean yieldsFewSolutions(TupleExpr operand) {
		return switch (operand) {
			case BindingSetAssignment _ -> true;
			case StatementPattern pattern -> pattern.getSubjectVar().hasValue();
			case LeftJoin optional -> yieldsFewSolutions(optional.getLeftArg())
					&& yieldsFewSolutions(optional.getRightArg());
			default -> onlyBinds(operand) || aggregatesWithoutGroupBy(operand);
		};
	}

	/** {@code BIND} without patterns: extensions of the empty group. */
	private static boolean onlyBinds(TupleExpr operand) {
		TupleExpr expr = operand;
		while (expr instanceof Extension extension) {
			expr = extension.getArg();
		}
		return expr instanceof SingletonSet;
	}

	/** A subquery that aggregates without GROUP BY, which yields one solution. */
	private static boolean aggregatesWithoutGroupBy(TupleExpr operand) {
		TupleExpr expr = operand;
		while (expr instanceof UnaryTupleOperator unary) {
			if (unary instanceof Group group) {
				return group.getGroupBindingNames().isEmpty();
			}
			expr = unary.getArg();
		}
		return false;
	}
}
