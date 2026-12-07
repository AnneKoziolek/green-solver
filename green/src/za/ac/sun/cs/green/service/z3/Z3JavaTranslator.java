package za.ac.sun.cs.green.service.z3;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.Stack;

import com.microsoft.z3.ArithExpr;
import com.microsoft.z3.ArrayExpr;
import com.microsoft.z3.BitVecExpr;
import com.microsoft.z3.BitVecNum;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.FuncDecl;
import com.microsoft.z3.IntExpr;
import com.microsoft.z3.IntNum;
import com.microsoft.z3.RealExpr;
import com.microsoft.z3.SeqExpr;
import com.microsoft.z3.Sort;
import com.microsoft.z3.Z3Exception;
import za.ac.sun.cs.green.expr.ArrayVariable;
import za.ac.sun.cs.green.expr.BVConstant;
import za.ac.sun.cs.green.expr.BVVariable;
import za.ac.sun.cs.green.expr.BoolConstant;
import za.ac.sun.cs.green.expr.Expression;
import za.ac.sun.cs.green.expr.FunctionCall;
import za.ac.sun.cs.green.expr.IntConstant;
import za.ac.sun.cs.green.expr.IntVariable;
import za.ac.sun.cs.green.expr.Operation;
import za.ac.sun.cs.green.expr.RealConstant;
import za.ac.sun.cs.green.expr.RealVariable;
import za.ac.sun.cs.green.expr.StringConstant;
import za.ac.sun.cs.green.expr.StringVariable;
import za.ac.sun.cs.green.expr.Variable;
import za.ac.sun.cs.green.expr.Visitor;
import za.ac.sun.cs.green.expr.VisitorException;
import za.ac.sun.cs.green.util.NotSatException;

public class Z3JavaTranslator extends Visitor {

	public static int timeoutMS = 30 * 1000;
	
	private Context context = null;

	private Stack<Expr> stack = null;
	
	private List<BoolExpr> domains = null;

	private List<BoolExpr> charAtHacks = null;
	
	private Map<Variable, Expr> v2e = null;

	private Map<String, Expr> charAts = null;

	private Map<String, BoolExpr> constraints = null;

	private Map<String, FuncDecl> functions = new HashMap<>();

	public Z3JavaTranslator(Context c) {
		this.context = c;
		stack = new Stack<Expr>();
		v2e = new HashMap<Variable, Expr>();
		domains = new LinkedList<BoolExpr>();
		charAts = new HashMap<String, Expr>();
		charAtHacks = new LinkedList<BoolExpr>();
		constraints = new HashMap<>();
	}
	public Z3GreenBridge getTranslationInternal() {
		Z3GreenBridge ret = new Z3GreenBridge();
		if (!stack.isEmpty())
			throw new IllegalStateException("Stack should be empty");
		ret.constraints_int = constraints;
		ret.domains = domains;
		ret.varNames = new HashSet<String>();
		for(Variable v : v2e.keySet())
			ret.varNames.add(v.getName());
		ret.charAts = charAts.keySet();
		return ret;
	}
	public void labelTranslation(String label) {
		this.constraints.put(label, (BoolExpr)stack.pop());
	}
	public Expr getTranslation() {
		Expr result = stack.pop();
		/* not required due to Bounder being used */
		/* not sure why this was commented out, it is clearly wrong, with or without bounder */
		for (BoolExpr expr : domains) {
			try {
				result = context.mkAnd((BoolExpr)result,expr);
			} catch (Z3Exception e) {
				e.printStackTrace();
			}
		}
		for (BoolExpr expr : charAtHacks) {
			try {
				result = context.mkAnd((BoolExpr)result,expr);
			} catch (Z3Exception e) {
				e.printStackTrace();
			}
		}
		/* was end of old comment */
		return result;
	}
	
	private static boolean isIntArithOrCompare(Operation.Operator op) {
		switch (op) {
			case EQ: case NE: case LT: case LE: case GT: case GE:
			case ADD: case SUB: case MUL: case DIV: case MOD:
				return true;
			default:
				return false;
		}
	}

	private static boolean isBitOperator(Operation.Operator op) {
		switch (op) {
			case BIT_AND: case BIT_OR: case BIT_XOR: case SHIFTL: case SHIFTR: case SHIFTUR:
				return true;
			default:
				return false;
		}
	}

	/** An integer term that is not a numeral, i.e. derived from a bounded IntVariable. */
	private static boolean isIntTerm(Expr e) {
		return e.isInt() && !e.isNumeral();
	}

	private Expr bvToInt(Expr e) {
		IntExpr origin = int2bvOrigin.get(e);
		if (origin != null) {
			return origin;
		}
		if (e instanceof BitVecNum) {
			java.math.BigInteger v = ((BitVecNum) e).getBigInteger();
			int size = ((BitVecNum) e).getSortSize();
			if (v.testBit(size - 1)) {
				v = v.subtract(java.math.BigInteger.ONE.shiftLeft(size));
			}
			return context.mkInt(v.toString());
		}
		return context.mkBV2Int((BitVecExpr) e, true);
	}

	/** Java int division (truncation toward zero) on Z3 integers; SMT-LIB div is Euclidean. */
	private IntExpr javaIntDiv(IntExpr a, IntExpr b) {
		IntExpr zero = context.mkInt(0);
		IntExpr absA = (IntExpr) context.mkITE(context.mkLt(a, zero), context.mkUnaryMinus(a), a);
		IntExpr absB = (IntExpr) context.mkITE(context.mkLt(b, zero), context.mkUnaryMinus(b), b);
		IntExpr q = (IntExpr) context.mkDiv(absA, absB);
		BoolExpr negative = context.mkXor(context.mkLt(a, zero), context.mkLt(b, zero));
		return (IntExpr) context.mkITE(negative, context.mkUnaryMinus(q), q);
	}

	private static boolean isNumericMixOperator(Operation.Operator op) {
		switch (op) {
			case EQ: case NE: case LT: case LE: case GT: case GE:
			case ADD: case SUB: case MUL: case DIV: case MOD:
				return true;
			default:
				return false;
		}
	}

	// int2bv(t) produced by R2BV, so toReal can use t instead of bv2int(int2bv(t)):
	// Z3 handles that round trip on top of nonlinear real terms very badly (timeouts).
	private final Map<Expr, IntExpr> int2bvOrigin = new HashMap<>();

	private Expr toReal(Expr e) {
		IntExpr origin = int2bvOrigin.get(e);
		if (origin != null) {
			return context.mkInt2Real(origin);
		}
		if (e.isBV()) {
			return context.mkInt2Real(context.mkBV2Int((BitVecExpr) e, true));
		}
		if (e.isInt()) {
			return context.mkInt2Real((IntExpr) e);
		}
		return e;
	}

	public Map<Variable, Expr> getVariableMap() {
		return v2e;
	}

	@Override
	public void postVisit(StringConstant stringConstant) throws VisitorException {
		
		SeqExpr expr;

		if (stringConstant.getValue().isEmpty()) {
			expr = context.mkEmptySeq(context.mkSeqSort(context.mkBitVecSort(32)));
		} else {
			expr = context.mkUnit(context.mkBV(stringConstant.getValue().charAt(0), 32));

			for (int i = 1 ; i < stringConstant.getValue().length() ; i++)
				expr = context.mkConcat(expr, context.mkUnit(context.mkBV(stringConstant.getValue().charAt(i), 32)));
		}

		stack.push(expr);
//		stack.push(context.mkString(stringConstant.getValue()));
	}
	
	@Override
	public void postVisit(IntConstant constant) {			
		try {
			stack.push(context.mkInt(constant.getValueLong()));
		} catch (Z3Exception e) {
			e.printStackTrace();
		}
	}

	@Override
	public void postVisit(BVConstant constant) {			
		try {
			BitVecNum bv = context.mkBV(constant.getValue(), constant.getSize());
			stack.push(bv);
		} catch (Z3Exception e) {
			e.printStackTrace();
		}
	}

	@Override
	public void postVisit(BoolConstant constant) {			
		try {
			stack.push(context.mkBool(constant.getValue()));
		} catch (Z3Exception e) {
			e.printStackTrace();
		}
	}

	@Override
	public void postVisit(RealConstant constant) {
		try {
			stack.push(context.mkReal(Double.toString(constant.getValue())));
		} catch (Z3Exception e) {
			e.printStackTrace();
		}
	}

	@Override
	public void postVisit(StringVariable stringVariable) throws VisitorException {
		Expr v = v2e.get(stringVariable);
		if(v == null)
		{
			v = context.mkEmptySeq(context.mkSeqSort(context.mkBitVecSort(32)));
//			v = context.mkConst(stringVariable.getName(), context.getStringSort());
//			if(stringVariable.observedLength > 0)
//				domains.add(context.mkLt(context.mkInt(stringVariable.observedLength), context.mkLength((SeqExpr) v)));
			v2e.put(stringVariable, v);
		}
		stack.push(v);
	}
	
	@Override
	public void postVisit(Variable variable) throws VisitorException {
		if(variable instanceof ArrayVariable)
		{
			throw new Error();
		}
	}
	@Override
	public void postVisit(IntVariable variable) {
		Expr v = v2e.get(variable);
		if (v == null) {
			Integer lower = variable.getLowerBound();
			Integer upper = variable.getUpperBound();
			try {
				v = context.mkIntConst(variable.getName());
				// now add bounds
				BoolExpr low  = context.mkGe((ArithExpr)v,(ArithExpr)context.mkInt(lower));
				BoolExpr high = context.mkLe((ArithExpr)v,(ArithExpr)context.mkInt(upper));
				domains.add(context.mkAnd(low,high));
			} catch (Z3Exception e) {
				e.printStackTrace();
			}
			v2e.put(variable, v);
		}
		stack.push(v);
	}
	@Override
	public void postVisit(BVVariable variable) {
		Expr v = v2e.get(variable);
		if (v == null) {
			Integer size = variable.getSize();
			try {
				v = context.mkBVConst(variable.getName(), size);
			} catch (Z3Exception e) {
				e.printStackTrace();
			}
			v2e.put(variable, v);
		}
		stack.push(v);
	}

	@Override
	public void postVisit(RealVariable variable) {
		Expr v = v2e.get(variable);
		if (v == null) {
//			long lower = (int) (double) variable.getLowerBound();
//			long upper = (int) (double) variable.getUpperBound();
			try {
				v = context.mkRealConst(variable.getName());
				// now add bounds
//				BoolExpr low  = context.mkGe((ArithExpr)v,(ArithExpr)context.mkReal(lower));
//				BoolExpr high = context.mkLe((ArithExpr)v,(ArithExpr)context.mkReal(upper));
//				domains.add(context.mkAnd(low,high));
			} catch (Z3Exception e) {
				e.printStackTrace();
			}
			v2e.put(variable, v);
		}
		stack.push(v);
	}
	
	@Override
	public void postVisit(ArrayVariable variable) throws VisitorException {
		Expr v = v2e.get(variable);
		if (v == null)
		{
			try {
				Sort range;
				String s = variable.getType().getName();
				switch (s) {
					case "boolean":
						range = context.mkBoolSort();
						break;
					case "byte":
						range = context.mkBitVecSort(32);
						break;
					case "short":
					case "char":
						range = context.mkBitVecSort(32);
						break;
					case "int":
						range = context.mkBitVecSort(32);
						break;
					case "long":
						range = context.mkBitVecSort(64);
						break;
					default:
						throw new Error("Not implemented");
				}
				v = context.mkArrayConst(variable.getName(), context.mkBitVecSort(32), range);
			} catch (Z3Exception e) {
				e.printStackTrace();
				throw e;
			}
			v2e.put(variable, v);
		}
		stack.push(v);
	}

	@Override
	public void postVisit(FunctionCall function) throws VisitorException {
		Expr[] args = new Expr[function.getArguments().length];

		for (int i = 0 ; i < args.length ; i++)
			args[args.length-1-i] = stack.pop();

        FuncDecl f = functions.get(function.getName());
        if (f == null) {
        	Sort domainRange = context.mkBitVecSort(32);
        	f = context.mkFuncDecl(function.getName(), new Sort[]{ context.mkIntSort() , domainRange }, domainRange);
        	functions.put(function.getName(), f);
		}

		stack.push(context.mkApp(f, args));
    }

	@Override
	public void postVisit(Operation operation) throws VisitorException {
		Expr l = null;
		Expr r = null;
		Expr o = null;
		int arity = operation.getOperator().getArity();
		if (arity == 2) {
			if (!stack.isEmpty()) {
				r = stack.pop();
			}
			if (!stack.isEmpty()) {
				l = stack.pop();
			}
		} else if (arity == 1) {
			if (!stack.isEmpty()) {
				l = stack.pop();
			}
		} else if(arity == 3)
		{
			if (!stack.isEmpty()) {
				o = stack.pop();
			}
			if (!stack.isEmpty()) {
				r = stack.pop();
			}
			if (!stack.isEmpty()) {
				l = stack.pop();
			}
		}
		// CoCoPath/UncertainTree: bounded-integer mode. Variables with an annotation domain are
		// IntVariables (Z3 Int with bounds) instead of 32-bit bit-vectors, because Z3 is slow on
		// bv2int inside nonlinear real arithmetic (measured: 83.8 s vs 0.45 s on 30 queries).
		// Where such a term meets a bit-vector, the bit-vector side becomes an integer (bit
		// operations go the other way). Unbounded variables stay bit-vectors.
		if (arity == 2 && l != null && r != null) {
			Operation.Operator op0 = operation.getOperator();
			if (isIntArithOrCompare(op0)) {
				if (isIntTerm(l) && r.isBV()) {
					r = bvToInt(r);
				} else if (isIntTerm(r) && l.isBV()) {
					l = bvToInt(l);
				}
			} else if (isBitOperator(op0)) {
				if (l.isInt() && r.isBV()) {
					l = context.mkInt2BV(((BitVecExpr) r).getSortSize(), (IntExpr) l);
				} else if (r.isInt() && l.isBV()) {
					r = context.mkInt2BV(((BitVecExpr) l).getSortSize(), (IntExpr) r);
				} else if (l.isInt() && r.isInt()) {
					l = context.mkInt2BV(32, (IntExpr) l);
					r = context.mkInt2BV(32, (IntExpr) r);
				}
			}
		}
		// CoCoPath/UncertainTree: mixed real / bit-vector (or int) operands, e.g. a JDK
		// conversion making an int out of a double inside an evaluator. Lift the
		// non-real side to real (signed bv2int, then to_real).
		if (arity == 2 && l != null && r != null && isNumericMixOperator(operation.getOperator())
				&& l.isReal() != r.isReal() && (l.isBV() || l.isInt() || l.isReal())
				&& (r.isBV() || r.isInt() || r.isReal())) {
			if (l.isReal()) {
				r = toReal(r);
			} else {
				l = toReal(l);
			}
		}
		try {
			switch (operation.getOperator()) {
			case NOT:
				stack.push(context.mkNot((BoolExpr) l));
				break;
			case EQ:
				if(l instanceof SeqExpr && r instanceof IntNum)
				{
					//comparing a string to a single char
					stack.push(context.mkEq(l, context.mkString(new String(new char[]{(char) ((IntNum)r).getInt()}))));
				}
				else if(r instanceof SeqExpr && l instanceof IntNum)
				{
					//comparing a string to a single char
					stack.push(context.mkEq(r, context.mkString(new String(new char[]{(char) ((IntNum)l).getInt()}))));
				}
				else if(l instanceof BitVecExpr && r instanceof IntNum)
				{
					r = context.mkBV(((IntNum)r).getInt(), ((BitVecExpr)l).getSortSize());
					stack.push(context.mkEq(l, r));
				}
				else if(r instanceof BitVecExpr && l instanceof IntNum)
				{
					l = context.mkBV(((IntNum)l).getInt64(), ((BitVecExpr)r).getSortSize());
					stack.push(context.mkEq(l, r));
				}
				else if(l instanceof BoolExpr && r instanceof IntNum)
				{
					stack.push(context.mkEq(l, context.mkBool(((IntNum)r).getInt64() != 0)));
				}
				else if(r instanceof BoolExpr && l instanceof IntNum)
				{
					stack.push(context.mkEq(context.mkBool(((IntNum)l).getInt64() != 0), r));
				}
				else if(r instanceof BoolExpr && l instanceof BitVecExpr)
				{
					stack.push(context.mkEq(context.mkNot(context.mkEq(l, context.mkBV(0, ((BitVecExpr)l).getSortSize()))), r)); 
				}
				else
					stack.push(context.mkEq(l, r));
				break;
			case NE:
				if(l instanceof SeqExpr && r instanceof IntNum)
				{
					//comparing a string to a single char
					stack.push(context.mkNot(context.mkEq(l, context.mkString(new String(new char[]{(char) ((IntNum)r).getInt()})))));
				}
				else if(r instanceof SeqExpr && l instanceof IntNum)
				{
					//comparing a string to a single char
					stack.push(context.mkNot(context.mkEq(r, context.mkString(new String(new char[]{(char) ((IntNum)l).getInt()})))));
				}
				else if(l instanceof BitVecExpr && r instanceof IntNum)
				{
					r = context.mkBV(((IntNum)r).getInt(), ((BitVecExpr)l).getSortSize());
					stack.push(context.mkNot(context.mkEq(l, r)));
				}
				else if(r instanceof BitVecExpr && l instanceof IntNum)
				{
					l = context.mkBV(((IntNum)l).getInt(), ((BitVecExpr)r).getSortSize());
					stack.push(context.mkNot(context.mkEq(l, r)));
				}
				else if(l instanceof BoolExpr && r instanceof IntNum)
				{
					stack.push(context.mkNot(context.mkEq(l, context.mkNot(context.mkEq(r, context.mkInt(0))))));
				}
				else
					stack.push(context.mkNot(context.mkEq(l, r)));
				break;
			case LT:
				if(r instanceof SeqExpr && l instanceof IntNum)
				{
					int v = ((IntNum)l).getInt();
					BoolExpr exp = null;
					for(char i = (char) (v +1); i <= 127; i++)
					{
						if(exp == null)
							exp = context.mkEq(l, context.mkUnit(context.mkBV(i, 32)));
						else
							exp = context.mkOr(exp,context.mkEq(l, context.mkUnit(context.mkBV(i, 32))));
					}
					if(exp == null)
						throw new NotSatException();
					stack.push(exp);
				}
				else if(r instanceof IntNum && l instanceof SeqExpr)
				{
					int v = ((IntNum)r).getInt();
					BoolExpr exp = null;
					for(char i = 0; i < v; i++)
					{
						if(exp == null)
							exp = context.mkEq(l, context.mkUnit(context.mkBV(i, 32)));
						else
							exp = context.mkOr(exp,context.mkEq(l, context.mkUnit(context.mkBV(i, 32))));
					}
					if(exp == null)
						throw new NotSatException();
					stack.push(exp);
				}
				else if(l instanceof BitVecExpr && r instanceof IntNum)
				{
					r = context.mkBV(((IntNum)r).getInt64(), ((BitVecExpr)l).getSortSize());
					stack.push(context.mkBVSLT((BitVecExpr) l, (BitVecExpr) r));
				}
				else if(r instanceof BitVecExpr && l instanceof IntNum)
				{
					l = context.mkBV(((IntNum)l).getInt64(), ((BitVecExpr)r).getSortSize());
					stack.push(context.mkBVSLT((BitVecExpr) l, (BitVecExpr) r));
				}
				else if(l instanceof BitVecExpr && r instanceof IntExpr)
				{
					r = context.mkInt2BV(((BitVecExpr)l).getSortSize(), (IntExpr)r);
					stack.push(context.mkBVSLT((BitVecExpr) l, (BitVecExpr) r));
				}
				else if(r instanceof BitVecExpr && l instanceof IntExpr)
				{
					l = context.mkInt2BV(((BitVecExpr)r).getSortSize(), (IntExpr)l);
					stack.push(context.mkBVSLT((BitVecExpr) l, (BitVecExpr) r));
				}
				else if(l instanceof BitVecExpr && r instanceof BitVecExpr)
				{
					stack.push(context.mkBVSLT((BitVecExpr) l, (BitVecExpr) r));
				}
				else
					stack.push(context.mkLt((ArithExpr) l, (ArithExpr) r));
				break;
			case LE:
				if(r instanceof SeqExpr && l instanceof IntNum)
				{
					int v = ((IntNum)l).getInt();
					BoolExpr exp = null;
					for(char i = (char) (v); i <= 127; i++)
					{
						if(exp == null)
							exp = context.mkEq(l, context.mkUnit(context.mkBV(i, 32)));
						else
							exp = context.mkOr(exp,context.mkEq(l, context.mkUnit(context.mkBV(i, 32))));
					}
					if(exp == null)
						throw new NotSatException();
					stack.push(exp);
				}
				else if(r instanceof IntNum && l instanceof SeqExpr)
				{
					int v = ((IntNum)r).getInt();
					BoolExpr exp = null;
					for(char i = 0; i <= v; i++)
					{
						if(exp == null)
							exp = context.mkEq(l, context.mkUnit(context.mkBV(i, 32)));
						else
							exp = context.mkOr(exp,context.mkEq(l, context.mkUnit(context.mkBV(i, 32))));
					}
					if(exp == null)
						throw new NotSatException();
					stack.push(exp);
				}
				else if(l instanceof BitVecExpr && r instanceof IntNum)
				{
					r = context.mkBV(((IntNum)r).getInt64(), ((BitVecExpr)l).getSortSize());
					stack.push(context.mkBVSLE((BitVecExpr) l, (BitVecExpr) r));
				}
				else if(r instanceof BitVecExpr && l instanceof IntNum)
				{
					l = context.mkBV(((IntNum)l).getInt64(), ((BitVecExpr)r).getSortSize());
					stack.push(context.mkBVSLE((BitVecExpr) l, (BitVecExpr) r));
				}
				else if(l instanceof BitVecExpr && r instanceof IntExpr)
				{
					r = context.mkInt2BV(((BitVecExpr)l).getSortSize(), (IntExpr)r);
					stack.push(context.mkBVSLE((BitVecExpr) l, (BitVecExpr) r));
				}
				else if(r instanceof BitVecExpr && l instanceof IntExpr)
				{
					l = context.mkInt2BV(((BitVecExpr)r).getSortSize(), (IntExpr)l);
					stack.push(context.mkBVSLE((BitVecExpr) l, (BitVecExpr) r));
				}
				else if(l instanceof BitVecExpr && r instanceof BitVecExpr)
				{
					stack.push(context.mkBVSLE((BitVecExpr) l, (BitVecExpr) r));
				}
				else
					stack.push(context.mkLe((ArithExpr) l, (ArithExpr) r));
				break;
			case GT:
				if(r instanceof SeqExpr && l instanceof IntNum)
				{
					int v = ((IntNum)l).getInt();
					BoolExpr exp = null;
					for(char i = 0; i < v; i++)
					{
						if(exp == null)
							exp = context.mkEq(r, context.mkUnit(context.mkBV(i, 32)));
						else
							exp = context.mkOr(exp,context.mkEq(r, context.mkUnit(context.mkBV(i, 32))));
					}
					if(exp == null)
						throw new NotSatException();
					stack.push(exp);
				}
				else if(r instanceof IntNum && l instanceof SeqExpr)
				{
					int v = ((IntNum)r).getInt();
					BoolExpr exp = null;
					for(char i = (char) (v+1); i <= 127; i++)
					{
						if(exp == null)
							exp = context.mkEq(l, context.mkString(Character.toString(i)));
						else
							exp = context.mkOr(exp,context.mkEq(l, context.mkString(Character.toString(i))));
					}
					if(exp == null)
						throw new NotSatException();
					stack.push(exp);
				}
				else if(l instanceof BitVecExpr && r instanceof IntNum)
				{
					r = context.mkBV(((IntNum)r).getInt64(), ((BitVecExpr)l).getSortSize());
					stack.push(context.mkBVSGT((BitVecExpr) l, (BitVecExpr) r));
				}
				else if(r instanceof BitVecExpr && l instanceof IntNum)
				{
					int sortSize = ((BitVecExpr)r).getSortSize();
					long val = ((IntNum)l).getInt64();
					l = context.mkBV(val, sortSize);
					stack.push(context.mkBVSGT((BitVecExpr) l, (BitVecExpr) r));
				}
				else if(l instanceof BitVecExpr && r instanceof IntExpr)
				{
					r = context.mkInt2BV(((BitVecExpr)l).getSortSize(), (IntExpr)r);
					stack.push(context.mkBVSGT((BitVecExpr) l, (BitVecExpr) r));
				}
				else if(r instanceof BitVecExpr && l instanceof IntExpr)
				{
					l = context.mkInt2BV(((BitVecExpr)r).getSortSize(), (IntExpr)l);
					stack.push(context.mkBVSGT((BitVecExpr) l, (BitVecExpr) r));
				}
				else if(r instanceof BitVecExpr && l instanceof BitVecExpr)
					stack.push(context.mkBVSGT((BitVecExpr) l, (BitVecExpr) r));
				else
					stack.push(context.mkGt((ArithExpr) l, (ArithExpr) r));
				break;
			case GE:
				if(r instanceof SeqExpr && l instanceof IntNum)
				{
					int v = ((IntNum)l).getInt();
					BoolExpr exp = null;
					for(char i = 0; i <= v; i++)
					{
						if(exp == null)
							exp = context.mkEq(l, context.mkUnit(context.mkBV(i, 32)));
						else
							exp = context.mkOr(exp,context.mkEq(l, context.mkUnit(context.mkBV(i, 32))));
					}
					if(exp == null)
						throw new NotSatException();
					stack.push(exp);
				}
				else if(r instanceof IntNum && l instanceof SeqExpr)
				{
					int v = ((IntNum)r).getInt();
					BoolExpr exp = null;
					for(char i = (char) v; i <= 127; i++)
						if(exp == null)
							exp = context.mkEq(l, context.mkUnit(context.mkBV(i, 32)));
						else
							exp = context.mkOr(exp,context.mkEq(l, context.mkUnit(context.mkBV(i, 32))));
					if(exp == null)
						throw new NotSatException();
					stack.push(exp);
				}
				else if(l instanceof BitVecExpr && r instanceof IntNum)
				{
					r = context.mkBV(((IntNum)r).getInt64(), ((BitVecExpr)l).getSortSize());
					stack.push(context.mkBVSGE((BitVecExpr) l, (BitVecExpr) r));
				}
				else if(r instanceof BitVecExpr && l instanceof IntNum)
				{
					l = context.mkBV(((IntNum)l).getInt64(), ((BitVecExpr)r).getSortSize());
					stack.push(context.mkBVSGE((BitVecExpr) l, (BitVecExpr) r));
				}
				else if(l instanceof BitVecExpr && r instanceof IntExpr)
				{
					r = context.mkInt2BV(((BitVecExpr)l).getSortSize(), (IntExpr)r);
					stack.push(context.mkBVSGE((BitVecExpr) l, (BitVecExpr) r));
				}
				else if(r instanceof BitVecExpr && l instanceof IntExpr)
				{
					l = context.mkInt2BV(((BitVecExpr)r).getSortSize(), (IntExpr)l);
					stack.push(context.mkBVSGE((BitVecExpr) l, (BitVecExpr) r));
				}
				else if (l instanceof BitVecExpr && r instanceof BitVecExpr)
					stack.push(context.mkBVSGE((BitVecExpr) l, (BitVecExpr) r));
				else
					stack.push(context.mkGe((ArithExpr) l, (ArithExpr) r));
				break;
			case AND:
				stack.push(context.mkAnd((BoolExpr) l, (BoolExpr) r));
				break;
			case OR:
				stack.push(context.mkOr((BoolExpr) l, (BoolExpr) r));
				break;
			case IMPLIES:
				stack.push(context.mkImplies((BoolExpr) l, (BoolExpr) r));
				break;
			case ITE:
				stack.push(context.mkITE((BoolExpr) l, r, o));
				break;
			case ADD:
				if (l.isBV() || r.isBV()) {
					if (l instanceof BitVecExpr && r instanceof IntNum)
						r = context.mkBV(((IntNum)r).getInt64(), ((BitVecExpr)l).getSortSize());
					if (r instanceof BitVecExpr && l instanceof IntNum)
						l = context.mkBV(((IntNum)l).getInt64(), ((BitVecExpr)r).getSortSize());
					if (l instanceof IntExpr && r instanceof BitVecExpr)
						l = context.mkInt2BV(((BitVecExpr)r).getSortSize(), (IntExpr)l);
					if (r instanceof IntExpr && l instanceof BitVecExpr)
						r = context.mkInt2BV(((BitVecExpr)l).getSortSize(), (IntExpr)r);
					stack.push(context.mkBVAdd((BitVecExpr) l, (BitVecExpr) r));
				} else {
					stack.push(context.mkAdd((ArithExpr) l, (ArithExpr) r));
				}
				break;
			case SUB:
				if (l.isBV() || r.isBV()) {
					if (l instanceof BitVecExpr && r instanceof IntNum)
						r = context.mkBV(((IntNum)r).getInt64(), ((BitVecExpr)l).getSortSize());
					if (r instanceof BitVecExpr && l instanceof IntNum)
						l = context.mkBV(((IntNum)l).getInt64(), ((BitVecExpr)r).getSortSize());
					if (l instanceof IntExpr && r instanceof BitVecExpr)
						l = context.mkInt2BV(((BitVecExpr)r).getSortSize(), (IntExpr)l);
					if (r instanceof IntExpr && l instanceof BitVecExpr)
						r = context.mkInt2BV(((BitVecExpr)l).getSortSize(), (IntExpr)r);
					stack.push(context.mkBVSub((BitVecExpr) l, (BitVecExpr) r));
				} else {
					stack.push(context.mkSub((ArithExpr) l, (ArithExpr) r));
				}
				break;
			case MUL:
				if (l.isBV() || r.isBV()) {
					if (l instanceof BitVecExpr && r instanceof IntNum)
						r = context.mkBV(((IntNum)r).getInt64(), ((BitVecExpr)l).getSortSize());
					if (r instanceof BitVecExpr && l instanceof IntNum)
						l = context.mkBV(((IntNum)l).getInt64(), ((BitVecExpr)r).getSortSize());
					if (l instanceof IntExpr && r instanceof BitVecExpr)
						l = context.mkInt2BV(((BitVecExpr)r).getSortSize(), (IntExpr)l);
					if (r instanceof IntExpr && l instanceof BitVecExpr)
						r = context.mkInt2BV(((BitVecExpr)l).getSortSize(), (IntExpr)r);
					stack.push(context.mkBVMul((BitVecExpr) l, (BitVecExpr) r));
				} else {
					stack.push(context.mkMul((ArithExpr) l, (ArithExpr) r));
				}
				break;
			case DIV:
				if (l.isBV() || r.isBV()) {
					if (l instanceof BitVecExpr && r instanceof IntNum)
						r = context.mkBV(((IntNum)r).getInt64(), ((BitVecExpr)l).getSortSize());
					if (r instanceof BitVecExpr && l instanceof IntNum)
						l = context.mkBV(((IntNum)l).getInt64(), ((BitVecExpr)r).getSortSize());
					if (l instanceof IntExpr && r instanceof BitVecExpr)
						l = context.mkInt2BV(((BitVecExpr)r).getSortSize(), (IntExpr)l);
					if (r instanceof IntExpr && l instanceof BitVecExpr)
						r = context.mkInt2BV(((BitVecExpr)l).getSortSize(), (IntExpr)r);
					stack.push(context.mkBVSDiv((BitVecExpr) l, (BitVecExpr) r));
				} else if (l.isInt() && r.isInt())
					stack.push(javaIntDiv((IntExpr) l, (IntExpr) r));
				else
					stack.push(context.mkDiv((ArithExpr) l, (ArithExpr) r));
				break;
			case MOD:
				if (l.isBV() || r.isBV()) {
					if (l instanceof BitVecExpr && r instanceof IntNum)
						r = context.mkBV(((IntNum)r).getInt64(), ((BitVecExpr)l).getSortSize());
					if (r instanceof BitVecExpr && l instanceof IntNum)
						l = context.mkBV(((IntNum)l).getInt64(), ((BitVecExpr)r).getSortSize());
					if (l instanceof IntExpr && r instanceof BitVecExpr)
						l = context.mkInt2BV(((BitVecExpr)r).getSortSize(), (IntExpr)l);
					if (r instanceof IntExpr && l instanceof BitVecExpr)
						r = context.mkInt2BV(((BitVecExpr)l).getSortSize(), (IntExpr)r);
					stack.push(context.mkBVSRem((BitVecExpr)l, (BitVecExpr)r));
				} else if (l.isReal() || r.isReal()) {
					// CoCoPath/UncertainTree: Java DREM/FREM, a - b * trunc(a / b) on reals
					// (GAPS.md D2, 2026-12-07). Both operands are real after the mix lifting.
					ArithExpr a = (ArithExpr) l;
					ArithExpr b = (ArithExpr) r;
					ArithExpr q = context.mkDiv(a, b);
					RealExpr zero = context.mkReal(0);
					ArithExpr trunc = (ArithExpr) context.mkITE(context.mkGe(q, zero),
							context.mkInt2Real(context.mkReal2Int((RealExpr) q)),
							context.mkUnaryMinus(context.mkInt2Real(
									context.mkReal2Int((RealExpr) context.mkUnaryMinus(q)))));
					stack.push(context.mkSub(a, context.mkMul(b, trunc)));
				} else
					// Java %: sign of the dividend, a - b * trunc(a / b)
					stack.push(context.mkSub((IntExpr) l,
							context.mkMul((IntExpr) r, javaIntDiv((IntExpr) l, (IntExpr) r))));
				break;
			case SHIFTL:
				if (r instanceof BitVecExpr && l instanceof IntNum)
					l = context.mkBV(((IntNum)l).getInt64(), ((BitVecExpr)r).getSortSize());
				if (l instanceof BitVecExpr || r instanceof BitVecExpr) {

					if (l instanceof BitVecExpr && r instanceof IntNum)
						r = context.mkBV(((IntNum)r).getInt64(), ((BitVecExpr)l).getSortSize());
					if (r instanceof BitVecExpr && l instanceof IntNum)
						l = context.mkBV(((IntNum)l).getInt64(), ((BitVecExpr)r).getSortSize());
					if (l instanceof IntExpr && r instanceof BitVecExpr)
						l = context.mkInt2BV(((BitVecExpr)r).getSortSize(), (IntExpr)l);
					if (r instanceof IntExpr && l instanceof BitVecExpr)
						r = context.mkInt2BV(((BitVecExpr)l).getSortSize(), (IntExpr)r);

					BitVecExpr bvl = (BitVecExpr)l;
					BitVecExpr bvr = (BitVecExpr)r;

					if (bvl.getSortSize() == 64 && bvr.getSortSize() < 64)
						r = context.mkSignExt(bvl.getSortSize() - bvr.getSortSize(), bvr);
				}

				{
					// Adjust for Java shift-left semantics
					// See https://docs.oracle.com/javase/specs/jls/se8/html/jls-15.html#jls-15.19
					BitVecExpr bvl = (BitVecExpr)l;
					BitVecExpr bvr = (BitVecExpr)r;

					switch (bvl.getSortSize()) {
						case 64:
							r = context.mkBVAND(bvr, context.mkBV(0x3f, 64));
							break;
						case 32:
							r = context.mkBVAND(bvr, context.mkBV(0x3f, 32));
							break;
						default:
							throw new Error("SHL on less than int");
					}
				}
				
				stack.push(context.mkBVSHL((BitVecExpr)l, (BitVecExpr)r));
				break;
			case SHIFTR:
				if (l instanceof BitVecExpr && r instanceof IntNum)
					r = context.mkBV(((IntNum)r).getInt64(), ((BitVecExpr)l).getSortSize());
				if (r instanceof BitVecExpr && l instanceof IntNum)
					l = context.mkBV(((IntNum)l).getInt64(), ((BitVecExpr)r).getSortSize());
				if (l instanceof IntExpr && r instanceof BitVecExpr)
					l = context.mkInt2BV(((BitVecExpr)r).getSortSize(), (IntExpr)l);
				if (r instanceof IntExpr && l instanceof BitVecExpr)
					r = context.mkInt2BV(((BitVecExpr)l).getSortSize(), (IntExpr)r);
				BitVecExpr bl = (BitVecExpr) l;
				BitVecExpr br = (BitVecExpr) r;

				br = context.mkExtract(5, 0, br);
				br = context.mkZeroExt(bl.getSortSize() - 6, br);
				stack.push(context.mkBVASHR(bl, br));
				break;
			case SHIFTUR:
				if (l instanceof BitVecExpr && r instanceof IntNum)
					r = context.mkBV(((IntNum)r).getInt64(), ((BitVecExpr)l).getSortSize());
				if (r instanceof BitVecExpr && l instanceof IntNum)
					l = context.mkBV(((IntNum)l).getInt64(), ((BitVecExpr)r).getSortSize());
				if (l instanceof IntExpr && r instanceof BitVecExpr)
					l = context.mkInt2BV(((BitVecExpr)r).getSortSize(), (IntExpr)l);
				if (r instanceof IntExpr && l instanceof BitVecExpr)
					r = context.mkInt2BV(((BitVecExpr)l).getSortSize(), (IntExpr)r);
				bl = (BitVecExpr) l;
				br = (BitVecExpr) r;

				br = context.mkExtract(5, 0, br);
				br = context.mkZeroExt(bl.getSortSize() - 6, br);
				stack.push(context.mkBVLSHR(bl, br));
				break;
			case ENDSWITH:
				stack.push(context.mkSuffixOf((SeqExpr) l, (SeqExpr) r));
				break;
			case STARTSWITH:
				stack.push(context.mkPrefixOf((SeqExpr) l, (SeqExpr) r));
				break;
			case LENGTH:
				stack.push(context.mkLength((SeqExpr) l));
				break;
			case SELECT:
				if (l.isArray())
					stack.push(context.mkSelect((ArrayExpr) l, r));
				else // Seq
					stack.push(context.mkAt((SeqExpr) l, (IntExpr) r));
				break;
			case EQUALS:
				stack.push(context.mkEq(l, r));
				break;
			case BIT_CONCAT:
				stack.push(context.mkConcat((BitVecExpr) l,(BitVecExpr) r));
				break;
			case I2BV:
				stack.push(context.mkInt2BV(operation.getImmediate1(), (IntExpr) l));
				break;
			case EXTRACT:
				if (l.isInt()) {
					stack.push(l); // bounded integer: extract of the low bits is the value itself
					break;
				}
				stack.push(context.mkExtract(operation.getImmediate1(), operation.getImmediate2(), (BitVecExpr)l));
				break;
			case SUBSTRING:
				stack.push(context.mkExtract((SeqExpr)l, (IntExpr) r, (IntExpr) o));
				break;
			case CHARAT:
				if (l.isConst() && r.isIntNum()) {
					String key = l.toString() + "_charat_" + ((IntNum) r).getInt();
					if (!charAts.containsKey(key)) {
						IntExpr e = context.mkIntConst(key);
						domains.add(context.mkAnd(context.mkGe(e, context.mkInt(0)), context.mkLe(e, context.mkInt(128))));
						charAts.put(key, e);
//						v2e.put(new IntVariable(key, 0, 128), e);
						Expr charToInt = null;
						for (int i = 0; i <= 128; i++) {
							if (charToInt == null)
								charToInt = context.mkInt(i);
							else
								charToInt = context.mkITE(context.mkEq(context.mkAt((SeqExpr) l, (IntExpr) r), context.mkString(String.valueOf((char) i))), context.mkInt(i), charToInt);
						}
						charAtHacks.add(context.mkEq(charToInt, e));
					}
					stack.push(context.mkInt2BV(32, (IntExpr) charAts.get(key)));
				}
				else
					stack.push(context.mkAt((SeqExpr)l, (IntExpr) r));
				break;
			case BIT_OR:
				if (l instanceof BitVecExpr && r instanceof IntNum)
					r = context.mkBV(((IntNum)r).getInt64(), ((BitVecExpr)l).getSortSize());
				if (r instanceof BitVecExpr && l instanceof IntNum)
					l = context.mkBV(((IntNum)l).getInt64(), ((BitVecExpr)r).getSortSize());
				if (l instanceof IntExpr && r instanceof BitVecExpr)
					l = context.mkInt2BV(((BitVecExpr)r).getSortSize(), (IntExpr)l);
				if (r instanceof IntExpr && l instanceof BitVecExpr)
					r = context.mkInt2BV(((BitVecExpr)l).getSortSize(), (IntExpr)r);
				stack.push(context.mkBVOR((BitVecExpr)l, (BitVecExpr)r));
				break;
			case BIT_AND:
				if (l instanceof BitVecExpr && r instanceof IntNum)
					r = context.mkBV(((IntNum)r).getInt64(), ((BitVecExpr)l).getSortSize());
				if (r instanceof BitVecExpr && l instanceof IntNum)
					l = context.mkBV(((IntNum)l).getInt64(), ((BitVecExpr)r).getSortSize());
				if (l instanceof IntExpr && r instanceof BitVecExpr)
					l = context.mkInt2BV(((BitVecExpr)r).getSortSize(), (IntExpr)l);
				if (r instanceof IntExpr && l instanceof BitVecExpr)
					r = context.mkInt2BV(((BitVecExpr)l).getSortSize(), (IntExpr)r);
				stack.push(context.mkBVAND((BitVecExpr)l, (BitVecExpr)r));
				break;
			case BIT_NOT:
				stack.push(context.mkBVNot((BitVecExpr)l));
				break;
			case BIT_XOR:
				if (l instanceof BitVecExpr && r instanceof IntNum)
					r = context.mkBV(((IntNum)r).getInt64(), ((BitVecExpr)l).getSortSize());
				if (r instanceof BitVecExpr && l instanceof IntNum)
					l = context.mkBV(((IntNum)l).getInt64(), ((BitVecExpr)r).getSortSize());
				if (l instanceof IntExpr && r instanceof BitVecExpr)
					l = context.mkInt2BV(((BitVecExpr)r).getSortSize(), (IntExpr)l);
				if (r instanceof IntExpr && l instanceof BitVecExpr)
					r = context.mkInt2BV(((BitVecExpr)l).getSortSize(), (IntExpr)r);
				stack.push(context.mkBVXOR((BitVecExpr)l, (BitVecExpr)r));
				break;
			case BV2I:
				if (l.isInt()) {
					stack.push(l);
					break;
				}
				stack.push(context.mkBV2Int((BitVecExpr)l, true));
				break;
			case STORE:
				o = stack.pop();
				stack.push(context.mkStore((ArrayExpr)o, l, r));
				break;
			case SIGN_EXT:
				if (l.isInt()) {
					stack.push(l); // bounded integer: sign extension keeps the value
					break;
				}
				stack.push(context.mkSignExt(operation.getImmediate1(), (BitVecExpr)l));
				break;
			case ZERO_EXT:
				if (l.isInt()) {
					stack.push(l); // only used for non-negative values (char/byte widening)
					break;
				}
				stack.push(context.mkZeroExt(operation.getImmediate1(), (BitVecExpr)l));
				break;
			case I2R:
				if (l.isBV())
					l = context.mkBV2Int((BitVecExpr)l, true);
				stack.push(context.mkInt2Real((IntExpr)l));
				break;
			case NEG:
				if (l.isBV())
					stack.push(context.mkBVNeg((BitVecExpr)l));
				else
					stack.push(context.mkUnaryMinus((ArithExpr)l));
				break;
			case CONCAT:
				if (!(r instanceof SeqExpr)) {
					if (r instanceof IntNum) {
						// Luís: I don't know how to extract the size of the BV from a SeqSort
						//       However, we only ever have SeqSort of BV32
						//       So I'm going to assume that it will be that
						//       If I'm wrong this will throw exceptions, so it'll be easy to catch
						r = context.mkBV(((IntNum) r).getInt(), 32);
					}
					r = context.mkUnit(r);
				} else if (!(l instanceof SeqExpr)) {
					if (l instanceof IntNum) {
						l = context.mkBV(((IntNum) l).getInt(), 32);
					}
					l = context.mkUnit(l);
				}
				stack.push(context.mkConcat((SeqExpr)l, (SeqExpr)r));
				break;
			case REPLACEFIRST:
				stack.push(context.mkReplace((SeqExpr)l, (SeqExpr)r, (SeqExpr)o));
				break;
			case BV2R:
				if (l.isInt()) {
					stack.push(context.mkInt2Real((IntExpr) l));
					break;
				}
				stack.push(context.mkInt2Real(context.mkBV2Int((BitVecExpr) l, true)));
				break;
			case R2I: {
				// CoCoPath/UncertainTree: floor (Z3 to_int).
				ArithExpr x = l.isBV() ? context.mkInt2Real(context.mkBV2Int((BitVecExpr) l, true))
						: (l.isInt() ? context.mkInt2Real((IntExpr) l) : (ArithExpr) l);
				stack.push(context.mkReal2Int((RealExpr) x));
				break;
			}
			case ROUND: {
				// CoCoPath/UncertainTree: Java Math.round(x) = floor(x + 0.5), as an Int.
				ArithExpr x = l.isBV() ? context.mkInt2Real(context.mkBV2Int((BitVecExpr) l, true))
						: (l.isInt() ? context.mkInt2Real((IntExpr) l) : (ArithExpr) l);
				stack.push(context.mkReal2Int((RealExpr) context.mkAdd(x, context.mkReal(1, 2))));
				break;
			}
			case R2BV: {
				// CoCoPath/UncertainTree: real -> Java int/long (truncation toward zero),
				// int -> BV of the given width.
				IntExpr t;
				if (l.isInt()) {
					// Bounded-integer mode: the result of a conversion from a real or an integer
					// term stays a mathematical integer, like the IntVariables. It agrees with
					// the Java int/long as long as the value fits (overflow assumption of the
					// bounded-integer mode). As int2bv(t), Z3 could not prove identities such as
					// round(double(round(x))) = round(x): bv2int(int2bv(to_int(..))) over real
					// terms ended UNKNOWN at the time limit (experiment H, 2026-12-06).
					stack.push(l);
					break;
				} else if (l.isBV()) {
					t = context.mkBV2Int((BitVecExpr) l, true);
				} else {
					RealExpr x = (RealExpr) l;
					RealExpr zero = context.mkReal(0);
					t = (IntExpr) context.mkITE(context.mkGe(x, zero), context.mkReal2Int(x),
							context.mkUnaryMinus(context.mkReal2Int((RealExpr) context.mkUnaryMinus(x))));
					stack.push(t);
					break;
				}
				Expr bv = context.mkInt2BV(operation.getImmediate1(), t);
				int2bvOrigin.put(bv, t);
				stack.push(bv);
				break;
			}
			case INDEXOFSTRING:
				stack.push(context.mkIndexOf((SeqExpr) l, (SeqExpr) r, (ArithExpr) o));
				break;
			default:
				throw new TranslatorUnsupportedOperation(
						"unsupported operation " + operation.getOperator());
			}
		} catch (Z3Exception e) {
			e.printStackTrace();
			throw e;
		}
	}
	
	public static class Z3GreenBridge{
		public Set<String> charAts;
		public Map<String, Expression> constraints;
		public Map<String, BoolExpr> constraints_int;
		public Expression metaConstraints;
		public List<BoolExpr> domains;
		public Set<String> varNames;
		public Collection<Expr> z3vars;
		public Collection<FuncDecl> functions;

		@Override
		public String toString() {
			return "Z3GreenBridge [charAts=" + charAts + ", constraints=" + constraints + ", metaConstraints=" + metaConstraints + "]";
		}
	
//		private void splitDisjunctions(Expression expr, Set<Expression> acc) {
//			if (expr instanceof Operation) {
//				Operation op = (Operation) expr;
//				if (op.getOperator() == Operator.AND) {
//					acc.add(op.getOperand(1));
//					splitDisjunctions(op.getOperand(0), acc);
//					return;
//				}
//			}
//			acc.add(expr);
//		}
		public Map<String, BoolExpr> convertToZ3(Context ctx) throws VisitorException {
			//First convert the regular constraints
			Z3JavaTranslator translator = new Z3JavaTranslator(ctx);
//			Set<Expression> disjunctions = new HashSet<>();
//			splitDisjunctions(constraints, disjunctions);
//			constraints.accept(translator);
			Map<String, BoolExpr> ret = new HashMap<>();
			
			for (Entry<String, Expression> e : constraints.entrySet()) {
				e.getValue().accept(translator);
				ret.put(e.getKey(), (BoolExpr) translator.getTranslation());
			}
//			System.out.println("Before charat nonsense: " + ret);

			Map<Variable,Expr> v2e = translator.v2e;
			z3vars = v2e.values();

			functions = new HashSet<>();
			functions.addAll(translator.functions.values());

			if (metaConstraints != null) {
				metaConstraints.accept(translator);
				ret.put(metaConstraints.toString(), (BoolExpr) translator.getTranslation());
			}
//			System.out.println("With constraints "+ ret);
			for(String s : charAts)
			{
				SeqExpr strVar = null;
				IntExpr strCharAtVar = null;
				String[] p = s.split("_charat_");
				for (Entry<Variable,Expr> e : v2e.entrySet())
				{
					if (e.getKey().getName().equals(p[0]))
						strVar = (SeqExpr) e.getValue();
					else if (e.getKey().getName().equals(s))
						strCharAtVar = (IntExpr) e.getValue();
				}
				int pos = Integer.valueOf(p[1]);
				Expr charToInt = null;
				IntExpr posExp = ctx.mkInt(pos);
				for (int i = 0; i <= 128; i++) {
					if (charToInt == null)
						charToInt = ctx.mkInt(i);
					else
						charToInt = ctx.mkITE(ctx.mkEq(ctx.mkAt(strVar, posExp), ctx.mkString(String.valueOf((char) i))), ctx.mkInt(i), charToInt);
				}
//				System.out.println(charToInt);
//				System.out.println(strCharAtVar);
				ret.put(s, ctx.mkEq(charToInt, strCharAtVar));
			}
			return ret;
		}
	}

	public Map<String, FuncDecl> getFunctions() {
		return functions;
	}

	public static void main(String[] args) throws IOException, ClassNotFoundException, VisitorException {
		FileInputStream fis = new FileInputStream(args[0]);
		ObjectInputStream ois = new ObjectInputStream(fis);

		Map<String, Expression> constraints = (Map<String, Expression>) ois.readObject();

		Context ctx = new Context();
		Z3JavaTranslator translator = new Z3JavaTranslator(ctx);

		int success = 0;
		for (Entry<String, Expression> e : constraints.entrySet()) {
			try {
				e.getValue().accept(translator);
				translator.getTranslation();
				translator.getVariableMap().values();
				translator.getFunctions().values();
				System.out.println("Translated " + (success++) + "/" + (constraints.size()-1) + " expressions");
			} catch (Throwable t) {
				System.out.println("Exception when translating label \"" + e.getKey() + "\"");
				throw t;
			}
		}
	}
}
