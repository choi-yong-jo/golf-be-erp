import java.nio.file.*;
import java.util.*;

/**
 * golf-be-erp API 인터페이스 정의서 (상세 블록형) Excel 생성기
 * <p>
 * 1 API 당 세로 블록: 제목 / Method·URL / 권한·응답 상태 / 설명 / Handler / Request 필드표 / 요청 예시 /
 * Response 필드표 / 응답 예시 / 오류 응답. 시트는 컨트롤러(@Tag)별, Summary 의 API ID 는 해당 블록으로 링크.
 * <p>
 * 파싱·xlsx 작성은 GenApiDoc 재사용 (같은 default package)
 *
 * <pre>
 *   javac -encoding UTF-8 -d tools/out tools/GenApiDoc.java tools/GenApiDocV2.java
 *   java -cp tools/out GenApiDocV2
 * </pre>
 *
 * 결과 : docs/{프로젝트폴더명}_인터페이스_정의서_v2.xlsx
 */
public class GenApiDocV2 {

	/** 위치 | 필드명 | Java 타입 | TS 타입 | 필수 | 제약조건 | 설명 */
	static final int[] WIDTHS = { 14, 34, 24, 22, 7, 24, 60 };
	static final int COLS = WIDTHS.length;

	static final int S_HEAD = GenApiDoc.S_HEAD, S_BODY = GenApiDoc.S_BODY, S_SECTION = GenApiDoc.S_SECTION,
			S_LABEL = GenApiDoc.S_LABEL, S_CODE = GenApiDoc.S_CODE, S_TITLE = GenApiDoc.S_TITLE,
			S_CENTER = GenApiDoc.S_CENTER, S_LINK = GenApiDoc.S_LINK;

	public static void main(String[] args) throws Exception {
		List<GenApiDoc.Controller> ctrls = GenApiDoc.load();

		List<GenApiDoc.XSheet> sheets = new ArrayList<>();
		GenApiDoc.XSheet summary = new GenApiDoc.XSheet("Summary", new int[] { 6, 22, 22, 34, 8, 46, 26, 40 });
		summary.freezeRow = 1;
		summary.add(GenApiDoc.XRow.of(S_HEAD, "No", "분류", "API ID", "API 명", "Method", "URL", "권한", "Handler"));
		sheets.add(summary);
		sheets.add(GenApiDoc.commonSheet());

		int total = 0;
		for (GenApiDoc.Controller c : ctrls) {
			GenApiDoc.XSheet s = new GenApiDoc.XSheet(c.tag(), WIDTHS);
			s.add(row(S_TITLE, c.tag() + "  (" + c.name() + ", " + c.endpoints().size() + "개 API)").merge("A:G"));
			if (!c.description().isEmpty()) s.add(row(S_BODY, c.description()).merge("A:G"));
			s.add(row(0));
			for (GenApiDoc.Endpoint e : c.endpoints()) {
				int blockRow = s.rows.size() + 1;
				appendApi(s, e);
				GenApiDoc.XRow r = GenApiDoc.XRow.of(S_BODY, String.valueOf(++total), c.tag(), e.id(), e.name(),
						e.method(), e.url(), e.auth(), e.handler()).center(0, 4);
				r.styles[2] = S_LINK;
				r.link(2, s.name, blockRow);
				summary.add(r);
			}
			sheets.add(s);
		}

		Path out = GenApiDoc.outPath("_v2");
		GenApiDoc.writeXlsx(out, sheets);
		System.out.println("TOTAL sheets=" + sheets.size() + " apis=" + total + " file=" + out + " size="
				+ Files.size(out) + "B");
	}

	// ---------- 블록 렌더링 ----------

	static void appendApi(GenApiDoc.XSheet s, GenApiDoc.Endpoint e) {
		s.add(new GenApiDoc.XRow(cells(e.id(), e.name()), styles(S_TITLE)).merge("B:G").height(20));
		s.add(new GenApiDoc.XRow(cells("Method", e.method(), "URL", e.url()),
				new int[] { S_LABEL, S_CENTER, S_LABEL, S_BODY, S_BODY, S_BODY, S_BODY }).merge("D:G"));
		s.add(new GenApiDoc.XRow(cells("권한", e.auth(), "", "응답 상태", GenApiDoc.statusLabel(e.status())),
				new int[] { S_LABEL, S_BODY, S_BODY, S_LABEL, S_BODY, S_BODY, S_BODY }).merge("B:C,E:G"));
		s.add(new GenApiDoc.XRow(cells("Content-Type", e.consumes().isEmpty() ? "-" : e.consumes(), "", "Handler",
				e.handler()), new int[] { S_LABEL, S_BODY, S_BODY, S_LABEL, S_BODY, S_BODY, S_BODY }).merge("B:C,E:G"));
		s.add(new GenApiDoc.XRow(cells("설명", e.description().isEmpty() ? e.name() : e.description()),
				new int[] { S_LABEL, S_BODY, S_BODY, S_BODY, S_BODY, S_BODY, S_BODY }).merge("B:G"));

		// Request
		String reqTitle = e.bodyType() != null
				? "Request  (Body: " + e.bodyTypeName() + (e.bodyRequired() ? "" : ", 본문 선택") + ")"
				: "Request";
		s.add(row(S_SECTION, reqTitle).merge("A:G"));
		s.add(GenApiDoc.XRow.of(S_HEAD, "위치", "필드명", "Java 타입", "TS 타입", "필수", "제약조건", "설명"));
		boolean any = false;
		if (!GenApiDoc.isPublic(e)) {
			s.add(fieldRow("Header", "Authorization", "String", "string", "Y", "", "Bearer {accessToken}"));
			any = true;
		}
		for (GenApiDoc.Param p : e.params()) {
			String desc = p.desc();
			if (!p.defVal().isEmpty()) desc = GenApiDoc.join("기본값 " + p.defVal(), desc);
			s.add(fieldRow(p.loc(), p.name(), GenApiDoc.display(p.type()), tsType(p.type()), p.required() ? "Y" : "N",
					"", desc));
			any = true;
		}
		for (GenApiDoc.Field f : e.bodyFields()) {
			s.add(fieldRow("Body", f.name(), GenApiDoc.display(f.type()), tsType(f.type()), f.required() ? "Y" : "N",
					f.valid(), f.desc()));
			any = true;
		}
		if (!any) s.add(fieldRow("없음", "", "", "", "", "", ""));
		s.add(new GenApiDoc.XRow(cells("요청 예시", e.requestExample()),
				new int[] { S_LABEL, S_CODE, S_CODE, S_CODE, S_CODE, S_CODE, S_CODE }).merge("B:G"));

		// Response
		String respTitle = switch (e.respKind()) {
		case "NONE" -> "Response  (본문 없음)";
		case "FILE" -> "Response  (파일 바이너리)";
		default -> "Response  (" + e.returnTypeName() + ")";
		};
		s.add(row(S_SECTION, respTitle).merge("A:G"));
		if (e.respKind().equals("JSON") && !e.respFields().isEmpty()) {
			s.add(GenApiDoc.XRow.of(S_HEAD, "구분", "필드 경로", "Java 타입", "TS 타입", "Null", "비고", "설명"));
			for (GenApiDoc.Field f : e.respFields()) {
				boolean primitive = GenApiDoc.display(f.type()).matches("int|long|short|byte|double|float|boolean");
				s.add(fieldRow(depthLabel(f.name()), f.name(), GenApiDoc.display(f.type()), tsType(f.type()),
						primitive || f.name().equals("[]") ? "N" : "Y", f.valid(), f.desc()));
			}
		} else if (e.respKind().equals("JSON")) {
			s.add(fieldRow("Body", "", GenApiDoc.display(e.returnType()), tsType(e.returnType()), "", "", ""));
		} else if (e.respKind().equals("FILE")) {
			s.add(fieldRow("Header", "Content-Type", "String", "string", "", "", "파일 MIME 타입"));
			s.add(fieldRow("Header", "Content-Disposition", "String", "string", "", "", "inline 또는 attachment; filename*=UTF-8''..."));
			s.add(fieldRow("Body", "(binary)", "Resource", "Blob", "", "", "파일 내용"));
		}
		s.add(new GenApiDoc.XRow(cells("응답 예시", e.responseExample()),
				new int[] { S_LABEL, S_CODE, S_CODE, S_CODE, S_CODE, S_CODE, S_CODE }).merge("B:G"));
		s.add(new GenApiDoc.XRow(cells("오류 응답", String.join("\n", e.errors())
				+ "\n→ { \"timestamp\": \"...\", \"status\": 409, \"message\": \"...\" }"),
				new int[] { S_LABEL, S_BODY, S_BODY, S_BODY, S_BODY, S_BODY, S_BODY }).merge("B:G"));
		s.add(row(0));
	}

	/** 응답 필드 구분: 최상위 / 하위 객체·배열 */
	static String depthLabel(String path) {
		if (path.equals("[]")) return "배열";
		String p = path.startsWith("[].") ? path.substring(3) : path;
		int depth = p.split("\\.").length - 1;
		return depth == 0 ? "Body" : "└".repeat(1) + " " + depth + "단계";
	}

	static GenApiDoc.XRow fieldRow(String... v) {
		GenApiDoc.XRow r = new GenApiDoc.XRow(cells(v), styles(S_BODY));
		return r.center(0, 4);
	}

	static GenApiDoc.XRow row(int style, String... v) {
		return new GenApiDoc.XRow(cells(v), styles(style));
	}

	static String[] cells(String... v) {
		String[] c = new String[COLS];
		Arrays.fill(c, "");
		for (int i = 0; i < v.length && i < COLS; i++) c[i] = v[i] == null ? "" : v[i];
		return c;
	}

	static int[] styles(int style) {
		int[] st = new int[COLS];
		Arrays.fill(st, style);
		return st;
	}

	// ---------- TypeScript 타입 ----------

	static String tsType(String javaType) {
		if (javaType == null) return "";
		String t = javaType.trim();
		String d = GenApiDoc.display(t);
		if (d.equals("String") || d.equals("char") || d.equals("Character") || d.equals("UUID")) return "string";
		if (d.matches("int|Integer|long|Long|short|Short|byte|Byte|float|Float|double|Double|BigDecimal|BigInteger"))
			return "number";
		if (d.equals("boolean") || d.equals("Boolean")) return "boolean";
		if (d.matches("LocalDateTime|LocalDate|LocalTime|Instant|OffsetDateTime|ZonedDateTime|YearMonth|Date"))
			return "string";
		if (d.contains("MultipartFile")) return d.startsWith("List") ? "File[]" : "File";
		List<String> ev = GenApiDoc.enumValues(t);
		if (!ev.isEmpty()) {
			String u = "'" + String.join("' | '", ev) + "'";
			return ev.size() <= 4 ? u : d;
		}
		String elem = GenApiDoc.collectionElem(t);
		if (elem != null) {
			String inner = tsType(elem);
			return (inner.contains("|") ? "(" + inner + ")" : inner) + "[]";
		}
		String raw = GenApiDoc.display(GenApiDoc.rawName(t));
		if (raw.matches("Map|HashMap|LinkedHashMap|EnumMap|SortedMap|TreeMap")) {
			List<String> a = GenApiDoc.genericArgsOrNull(t);
			if (a != null && a.size() == 2) {
				List<String> kv = GenApiDoc.enumValues(a.get(0));
				String k = kv.isEmpty() ? "string" : GenApiDoc.display(a.get(0));
				return "Record<" + k + ", " + tsType(a.get(1)) + ">";
			}
			return "Record<string, unknown>";
		}
		if (raw.equals("Object") || raw.equals("JsonNode")) return "unknown";
		return d;
	}
}
