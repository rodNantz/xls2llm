package es.rodrigonant.p2ai.xls2llm.model;

import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;

/**
 * Question example:
 *
 * rowSystemQuestions: [ 
 * 					  "Para cada comentário, identifique se apresenta conteúdo contra (de ataque ou crítica) ao Nordeste [...]",
 * 				 	  "V1 [POS_NOR]: Nesta categoria, procura-se identificar o posicionamento dos comentaristas [...]",
 * 					  "V2 [...]"
 * 			  	 	   ],
 * mainQuestion: "Analise os seguntes tweets: ",
 * nextLines: [
 * 				"eu sou do nordeste e sou [...]", 
 *				"Brasil, campeão mundial de geração de energia [...]"
 * 			  ]
 * 
 */
public class Question {

	// cada linha do header (idx==0) tem várias colunas
	private List<String[]> rowSystemQuestions; 
	private String rowUserQuestion; 
	// linhas idx > 0
	private List<String> nextLines;
	private List<Long> commentIds;
	private final Map<Long, String> secondPassModes = new HashMap<>();
	private final Map<Long, String> secondPassContexts = new HashMap<>();
	private final Map<Long, Integer> secondPassAttempts = new HashMap<>();
	private final Map<Long, Integer> secondPassMaxAttempts = new HashMap<>();
	private final Map<Long, Boolean> finalRetakes = new HashMap<>();

	
	public Question(String mainQuestion) {
		setRowZeroSystemQuestions(new ArrayList<>());
		rowUserQuestion = mainQuestion;
		nextLines = new ArrayList<>();
		commentIds = new ArrayList<>();
	}

	
	public void setAddQuestion(char code, String rowZeroQuestion) {
		if (code == 'S')
			addRowZeroSystemQuestion(rowZeroQuestion);
		else
			this.rowUserQuestion = rowZeroQuestion;
	}
	
	public List<String> getNextLines() {
		return nextLines;
	}

	public void setNextLines(List<String> nextLines) {
		this.nextLines = nextLines;
		while (commentIds.size() < nextLines.size()) commentIds.add((long) commentIds.size());
	}

	public List<Long> getCommentIds() { return commentIds; }

	public void setCommentIds(List<Long> commentIds) { this.commentIds = commentIds; }

	public void addNextLine(long commentId, String rowLine) {
		commentIds.add(commentId);
		nextLines.add(rowLine);
	}

	public void addNextLine(String rowLine) {
		addNextLine((long) commentIds.size(), rowLine);
	}

	public void setSecondPassContext(long commentId, String mode, String context) {
		setSecondPassContext(commentId, mode, context, 1, 1, true);
	}

	public void setSecondPassContext(long commentId, String mode, String context,
			int attempt, int maxAttempts, boolean finalRetake) {
		secondPassModes.put(commentId, mode);
		if (context != null && !context.isBlank()) secondPassContexts.put(commentId, context);
		secondPassAttempts.put(commentId, attempt);
		secondPassMaxAttempts.put(commentId, maxAttempts);
		finalRetakes.put(commentId, finalRetake);
	}
	
	public String getRowZeroUserQuestion() {
		return rowUserQuestion;
	}

	public void setRowZeroUserQuestion(String rowZeroUserQuestion) {
		this.rowUserQuestion = rowZeroUserQuestion;
	}
	
	public List<String[]> getRowZeroSystemQuestions() {
		return rowSystemQuestions;
	}

	public String getRowZeroSystemQuestionsString() {
		StringBuilder sb = new StringBuilder();
		for (String[] qLine: rowSystemQuestions) {
			for (String col : qLine) {
				sb.append(col);
				sb.append("\n");
			}
			sb.append("\n");
		}
		return sb.toString();
	}
	
	public void setRowZeroSystemQuestions(List<String[]> rowQuestion) {
		this.rowSystemQuestions = rowQuestion;
	}
	
	public void addRowZeroSystemQuestion(String... questions) {
		this.rowSystemQuestions.add(questions);
	}
	
	public List<Question> split(int batchSize){
		List<Question> qsts = new ArrayList<Question>();
		if (nextLines != null) {
			int tL = 0;
			int bL = 0;
			Question q = null;
			for (String nLine: nextLines) {
				if (bL == 0) {
					q = new Question(this.rowUserQuestion);
					q.setRowZeroSystemQuestions(rowSystemQuestions);
				}
				q.addNextLine(commentIds.get(tL), nLine);
				bL++;
				tL++;
				if (bL == batchSize || tL == nextLines.size()) {
					bL = 0;
					qsts.add(q);
				}
			}
		} else {
			qsts.add(this);
		}
		
		return qsts;
	}
	
	@Override
	public String toString() {
		return toString(true);
	}	
	
	public String toString(boolean includeSystemQst) {
		return toString(includeSystemQst, null);
	}
	
	public String toString(boolean includeSystemQst, Integer lineLimit) {
		StringBuilder sb = new StringBuilder();
		if (includeSystemQst) {
			for (String[] qLine: rowSystemQuestions) {
				for (String col : qLine) {
					sb.append(col);
					sb.append("\n");
				}
				sb.append("\n");
			}
		}
		
		sb.append(rowUserQuestion);
		
		sb.append("\n\n");
		
		int i = 0;
		if (nextLines != null) {
			for (String nLine: nextLines) {
				if (lineLimit != null && i >= lineLimit)
					break;
				long commentId = commentIds.get(i);
				sb.append("{\"commentId\": ").append(commentId).append(", \"text\": \"")
				  .append(escapeJson(nLine)).append("\"");
				if (secondPassModes.containsKey(commentId)) {
					sb.append(", \"secondPassMode\": \"").append(escapeJson(secondPassModes.get(commentId))).append("\"");
					String context = secondPassContexts.get(commentId);
					if (context != null) sb.append(", \"previousResultContext\": \"").append(escapeJson(context)).append("\"");
					sb.append(", \"retakeAttempt\": ").append(secondPassAttempts.get(commentId));
					sb.append(", \"maxRetakes\": ").append(secondPassMaxAttempts.get(commentId));
					sb.append(", \"finalRetake\": ").append(finalRetakes.get(commentId));
				}
				sb.append("}");
				sb.append("\n\n");
				i++;
			}
		}
		
		return sb.toString();
	}

	private String escapeJson(String value) {
		if (value == null) return "";
		return value.replace("\\", "\\\\").replace("\"", "\\\"")
				.replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
	}

}
