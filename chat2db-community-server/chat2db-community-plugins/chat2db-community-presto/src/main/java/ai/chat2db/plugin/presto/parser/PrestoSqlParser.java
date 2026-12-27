package ai.chat2db.plugin.presto.parser;

import ai.chat2db.mysql.parser.base.MySqlLexer;
import ai.chat2db.plugin.mysql.parser.MysqlSqlParser;
import org.antlr.v4.runtime.BailErrorStrategy;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonToken;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.Lexer;
import org.antlr.v4.runtime.ListTokenSource;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.misc.ParseCancellationException;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

public class PrestoSqlParser extends MysqlSqlParser {

    private record OpenDelimiter(CommonToken token, boolean subscript) {
    }

    @Override
    protected Lexer getLexer(String sql) {
        // In Presto a backslash cannot escape a quote, and # cannot start a line comment.
        // Change only the lexer's lookahead. Keep the original text and code-point offsets.
        var source = CharStreams.fromString(sql);
        boolean remapped = sql.indexOf('\\') >= 0 || sql.indexOf('#') >= 0;
        var input = remapped ? CharStreams.fromString(sql.replace('\\', '\u0001').replace('#', '\u0001')) : source;
        return new MySqlLexer(input) {
            @Override
            public Token emit() {
                if (getType() == END_SYMBOLE) {
                    // The MySQL rule consumes punctuation after END as a custom delimiter.
                    // In a Presto CASE, lex the next bracket, operator or comment separately.
                    _input.seek(_tokenStartCharIndex + 3);
                    setLine(_tokenStartLine);
                    setCharPositionInLine(_tokenStartCharPositionInLine + 3);
                    _hitEOF = false; // A trailing ']' may have reached EOF before the rewind.
                    setType(END);
                    setText(null);
                }
                if (remapped) {
                    setText(source.getText(Interval.of(_tokenStartCharIndex, getCharIndex() - 1)));
                }
                return super.emit();
            }
        };
    }

    @Override
    protected CommonTokenStream createTokenStream(Lexer lexer) {
        CommonTokenStream stream = super.createTokenStream(lexer);
        stream.fill();
        List<Token> tokens = stream.getTokens();
        List<Token> expanded = null;
        Deque<OpenDelimiter> opens = new ArrayDeque<>();
        CommonToken previous = null;
        for (Token token : tokens) {
            CommonToken current = (CommonToken) token;
            if (current.getType() == MySqlLexer.ERROR_RECONGNIGION) {
                // Do not let the shared lexer silently discard an unmatched bracket.
                current.setChannel(Token.DEFAULT_CHANNEL);
                if ("[".equals(current.getText())) {
                    boolean constructor = previous != null && previous.getType() == MySqlLexer.ARRAY;
                    opens.push(new OpenDelimiter(current, !constructor));
                    if (constructor) {
                        // Without this disambiguation ARRAY[(SELECT ...)] can be read as an
                        // identifier and a second SELECT. Keep ARRAY in the source interval.
                        stream.seek(current.getTokenIndex() + 1);
                        if (stream.LA(1) == MySqlLexer.LR_BRACKET) {
                            previous.setChannel(Token.HIDDEN_CHANNEL);
                        }
                    } else {
                        // Unlike ARRAY[...], a postfix subscript needs a left operand. A binary-only
                        // operator requires one, with zero width so the original SQL stays intact.
                        if (expanded == null) {
                            expanded = new ArrayList<>(tokens.subList(0, current.getTokenIndex()));
                        }
                        CommonToken operator = new CommonToken(current);
                        operator.setType(MySqlLexer.BIT_XOR_OP);
                        operator.setText("");
                        operator.setStopIndex(current.getStartIndex() - 1);
                        expanded.add(operator);
                    }
                } else if ("]".equals(current.getText()) && !opens.isEmpty()
                        && opens.peek().token().getType() == MySqlLexer.ERROR_RECONGNIGION) {
                    opens.pop().token().setType(MySqlLexer.LR_BRACKET);
                    current.setType(MySqlLexer.RR_BRACKET);
                }
            } else if (current.getType() == MySqlLexer.LR_BRACKET) {
                opens.push(new OpenDelimiter(current, false));
            } else if (current.getType() == MySqlLexer.RR_BRACKET && !opens.isEmpty()) {
                opens.pop();
            } else if (current.getType() == MySqlLexer.SEMI) {
                opens.clear();
            } else if (!opens.isEmpty() && opens.peek().token().getType() == MySqlLexer.ERROR_RECONGNIGION
                    && (current.getType() == MySqlLexer.SELECT
                    || (opens.peek().subscript() && current.getType() == MySqlLexer.COMMA))) {
                // A subscript takes one expression. A scalar subquery needs its own parentheses.
                current.setType(MySqlLexer.ERROR_RECONGNIGION);
            }
            if (current.getChannel() == Token.DEFAULT_CHANNEL) {
                previous = current;
            }
            if (expanded != null) {
                expanded.add(current);
            }
        }
        // Re-evaluate the first visible token after changing channels.
        stream.seek(0);
        return expanded == null ? stream : new CommonTokenStream(new ListTokenSource(expanded));
    }

    @Override
    public boolean isSelect(String sql) {
        // Require a single top-level SELECT. Recovery can omit a bad tail, and the visitor
        // can report an inner SELECT for a statement such as CREATE TABLE AS SELECT.
        if (sql == null || sql.isBlank()) {
            return false;
        }
        var tokens = createTokenStream(getLexer(sql));
        tokens.fill();
        if (tokens.getTokens().stream().anyMatch(token -> token.getType() == MySqlLexer.INTO)) {
            return false;
        }
        parser.setTokenStream(tokens);
        parser.removeErrorListeners();
        parser.setErrorHandler(new BailErrorStrategy());
        try {
            var statements = parser.root().sqlStatements();
            if (statements == null || !statements.DELIMITER_STATEMENT().isEmpty()
                    || statements.sqlStatement().size() != 1) {
                return false;
            }
            var dml = statements.sqlStatement(0).dmlStatement();
            return dml != null && dml.selectStatement() != null;
        } catch (ParseCancellationException invalid) {
            return false;
        }
    }
}
