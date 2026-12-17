import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.zip.*;

/**
 * golf-be-erp API 인터페이스 정의서 Excel 생성기 (목록형: 1 API = 1 행)
 * <p>
 * 파싱 대상 (src/main/java/com/golf/erp)
 * <ul>
 * <li>@RestController : @Tag(name) → 시트, @RequestMapping(클래스) + @Get/Post/Put/Patch/DeleteMapping → URL</li>
 * <li>@Operation(summary, description) → API 명·설명 (없으면 메서드 Javadoc 또는 Method/URL 로 추정)</li>
 * <li>@PathVariable / @RequestParam(required, defaultValue) / @RequestPart / @RequestBody(required)</li>
 * <li>*Dtos.java 의 중첩 record (컴포넌트 + jakarta.validation 제약 + record Javadoc 의 "필드: 설명")</li>
 * <li>반환 타입 그대로가 응답 본문 (래퍼 없음). PageResult&lt;T&gt; 등 제네릭 치환, enum 값 목록 표시</li>
 * <li>@ResponseStatus → 응답 상태 코드, ResponseEntity&lt;Resource&gt; → 파일 스트림</li>
 * <li>권한 : SecurityConfig.PUBLIC(인증 불필요) + ErpModule(URL → {MODULE}_READ/WRITE)</li>
 * </ul>
 * 같은 이름의 record 가 여러 모듈에 있으므로(BookingResponse 등) 타입은 import/패키지 기준으로 FQN 해석한다.
 * <p>
 * 실행 (프로젝트 루트에서):
 *
 * <pre>
 *   java -Dfile.encoding=UTF-8 tools/GenApiDoc.java  # 목록형만 생성 (Windows 는 인코딩 옵션 필수, PowerShell 은 "-D..." 로 감쌀 것)
 *   javac -encoding UTF-8 -d tools/out tools/GenApiDoc.java tools/GenApiDocV2.java
 *   java -cp tools/out GenApiDoc                    # 목록형
 *   java -cp tools/out GenApiDocV2                  # 상세 블록형
 * </pre>
 *
 * 결과 : docs/{프로젝트폴더명}_인터페이스_정의서.xlsx
 */
public class GenApiDoc {

	static final Path SRC = Paths.get("src/main/java");
	static final String BASE_PKG = "com.golf.erp";
	static final Path BASE_DIR = SRC.resolve(BASE_PKG.replace('.', '/'));

	/** 시트 순서(모듈 패키지 기준). 목록에 없는 패키지는 뒤에 이름순으로 붙는다. */
	static final List<String> MODULE_ORDER = List.of("system", "member", "course", "fee", "teetime", "reservation",
			"payment", "round", "billing", "settlement", "resource", "hr", "equipment", "facility", "lodging", "store",
			"inventory", "rental", "crm", "board", "accounting", "file", "dashboard", "audit");

	/** 같은 패키지 안 컨트롤러 순서 (지정이 없으면 이름순) */
	static final List<String> CONTROLLER_ORDER = List.of("AuthController", "AdminUserController", "RoleController",
			"GolfCourseController", "CourseController", "FeeController", "ServiceFeeController",
			"RoundBillingController", "DailySettlementController", "FacilityController",
			"FacilityRoomTypeController", "FacilityBookingController", "LodgingRoomTypeController",
			"LodgingRoomController", "LodgingBookingController", "StoreController", "StoreMenuController",
			"StoreOrderController", "InventoryController", "PurchaseOrderController", "RentalEquipmentController",
			"RentalController", "PromotionController", "NotificationController");

	static final int MAX_DEPTH = 4;
	static final int CELL_MAX = 32000;

	// ======================================================================
	// 모델
	// ======================================================================

	/** 소스 파일 (패키지/import 는 타입 해석 문맥) */
	record SrcFile(Path path, String pkg, List<String> imports, String text, String skel) {}

	/** 타입 선언 (최상위 또는 중첩 record/class/enum/interface) */
	static final class TypeDecl {
		String name, kind, fqn, parentFqn, header, body, javadoc;
		List<String> typeParams = List.of();
		SrcFile file;
		int start, end;

		boolean isEnum() { return kind.equals("enum"); }
	}

	/** DTO 필드(record 컴포넌트/클래스 필드) — type 은 FQN 으로 해석된 상태 */
	record Comp(String name, String type, Map<String, String> anns, String desc) {}

	/** 평탄화된 필드 행 */
	record Field(String name, String type, boolean required, String valid, String desc) {}

	record Param(String loc, String name, String type, boolean required, String defVal, String desc) {}

	record Endpoint(String id, String tag, String controller, String handler, String name, String description,
			String method, String url, String auth, String consumes, List<Param> params, String bodyType,
			boolean bodyRequired, List<Field> bodyFields, String returnType, int status, String respKind,
			List<Field> respFields, String requestExample, String responseExample, List<String> errors) {

		String bodyTypeName() { return bodyType == null ? null : display(bodyType); }
		String returnTypeName() { return returnType == null ? null : display(returnType); }
	}

	record Controller(String name, String tag, String description, String basePath, List<Endpoint> endpoints) {}

	record AuthRule(String code, String label, List<String> patterns) {}

	// ======================================================================
	// 인덱스
	// ======================================================================

	static final List<SrcFile> FILES = new ArrayList<>();
	static final Map<String, List<TypeDecl>> BY_SIMPLE = new HashMap<>();
	static final Map<String, TypeDecl> BY_FQN = new HashMap<>();
	static final List<String> PUBLIC_PATHS = new ArrayList<>();
	static final List<AuthRule> AUTH_RULES = new ArrayList<>();

	public static void main(String[] args) throws Exception {
		List<Controller> ctrls = load();

		List<XSheet> sheets = new ArrayList<>();
		XSheet summary = new XSheet("Summary", new int[] { 6, 22, 22, 34, 8, 46, 26, 40 });
		summary.freezeRow = 1;
		summary.add(XRow.of(S_HEAD, "No", "분류", "API ID", "API 명", "Method", "URL", "권한", "Handler"));
		sheets.add(summary);
		sheets.add(commonSheet());

		int total = 0;
		for (Controller c : ctrls) {
			XSheet s = new XSheet(c.tag(), new int[] { 5, 20, 28, 40, 8, 40, 24, 28, 24, 34, 50, 45, 12, 55, 55 });
			s.freezeRow = 1;
			s.autoFilter = true;
			s.add(XRow.of(S_HEAD, "No", "API ID", "API 명", "설명", "Method", "URL", "권한", "Request Header",
					"Path Variable", "Query / Form Param", "Request Body", "Request 예시", "Response 상태", "Response",
					"Response 예시"));
			int no = 1;
			for (Endpoint e : c.endpoints()) {
				String hdr = headerText(e);
				s.add(XRow.of(S_BODY, String.valueOf(no++), e.id(), e.name(), e.description(), e.method(), e.url(),
						e.auth(), hdr, paramText(e, "Path"), paramText(e, "Query", "Form"), bodyText(e),
						e.requestExample(), statusText(e), respText(e), e.responseExample()).center(0, 4, 12));
				XRow r = XRow.of(S_BODY, String.valueOf(++total), c.tag(), e.id(), e.name(), e.method(), e.url(),
						e.auth(), e.handler()).center(0, 4);
				r.styles[2] = S_LINK;
				r.link(2, s.name, s.rows.size());
				summary.add(r);
			}
			sheets.add(s);
		}

		Path out = outPath("");
		writeXlsx(out, sheets);
		System.out.println("TOTAL sheets=" + sheets.size() + " endpoints=" + total + " file=" + out + " size="
				+ Files.size(out) + "B");
	}

	static Path outPath(String suffix) throws IOException {
		String projectNm = Paths.get("").toAbsolutePath().getFileName().toString();
		Path out = Paths.get("docs", projectNm + "_인터페이스_정의서" + suffix + ".xlsx");
		Files.createDirectories(out.getParent());
		return out;
	}

	/** 소스 인덱싱 + 전체 컨트롤러 파싱 (GenApiDocV2 에서도 사용) */
	static List<Controller> load() throws IOException {
		if (!Files.isDirectory(BASE_DIR))
			throw new IllegalStateException("소스 경로가 없습니다: " + BASE_DIR.toAbsolutePath() + " (프로젝트 루트에서 실행)");
		buildIndex();
		loadSecurity();
		List<Controller> out = new ArrayList<>();
		Set<String> sheetNames = new HashSet<>(List.of("Summary", "공통"));
		for (SrcFile f : controllerFiles()) {
			Controller c = parseController(f);
			if (c == null) continue;
			String nm = uniqueSheetName(c.tag(), sheetNames);
			out.add(new Controller(c.name(), nm, c.description(), c.basePath(), c.endpoints()));
			System.out.printf("%-28s %-22s : %d endpoints%n", c.name(), nm, c.endpoints().size());
		}
		return out;
	}

	// ======================================================================
	// 소스 인덱싱
	// ======================================================================

	static void buildIndex() throws IOException {
		FILES.clear();
		BY_SIMPLE.clear();
		BY_FQN.clear();
		try (var s = Files.walk(SRC)) {
			for (Path p : s.filter(x -> x.toString().endsWith(".java")).sorted().toList()) {
				String text = Files.readString(p, StandardCharsets.UTF_8).replace("\r\n", "\n");
				String skel = skeleton(text);
				Matcher pm = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;").matcher(skel);
				String pkg = pm.find() ? pm.group(1) : "";
				List<String> imports = new ArrayList<>();
				Matcher im = Pattern.compile("(?m)^\\s*import\\s+(?:static\\s+)?([\\w.]+(?:\\.\\*)?)\\s*;").matcher(skel);
				while (im.find()) imports.add(im.group(1));
				SrcFile f = new SrcFile(p, pkg, imports, text, skel);
				FILES.add(f);
				indexTypes(f);
			}
		}
	}

	static void indexTypes(SrcFile f) {
		String skel = f.skel(), text = f.text();
		List<TypeDecl> decls = new ArrayList<>();
		Matcher m = Pattern.compile("(?<![\\w@.])(record|class|enum|interface)\\s+([A-Z]\\w*)").matcher(skel);
		while (m.find()) {
			TypeDecl d = new TypeDecl();
			d.kind = m.group(1);
			d.name = m.group(2);
			d.file = f;
			d.start = m.start();
			int i = skipWs(skel, m.end());
			if (i < skel.length() && skel.charAt(i) == '<') {
				int gt = matchAngle(skel, i);
				List<String> tps = new ArrayList<>();
				for (String tp : splitTop(text.substring(i + 1, gt))) tps.add(tp.trim().split("\\s+")[0]);
				d.typeParams = tps;
				i = skipWs(skel, gt + 1);
			}
			if (d.kind.equals("record")) {
				if (i >= skel.length() || skel.charAt(i) != '(') continue;
				int close = matchParen(skel, i);
				d.header = text.substring(i + 1, close);
				i = close + 1;
			}
			int open = skel.indexOf('{', i);
			if (open < 0) continue;
			int close = matchBrace(skel, open);
			d.body = text.substring(open + 1, close);
			d.end = close;
			d.javadoc = javadocBefore(f, d.start);
			decls.add(d);
		}
		// 바깥 타입(중첩 관계) 계산 → FQN
		for (TypeDecl d : decls) {
			TypeDecl outer = null;
			for (TypeDecl o : decls)
				if (o != d && o.start < d.start && o.end > d.start && (outer == null || o.start > outer.start)) outer = o;
			d.parentFqn = outer == null ? f.pkg() : null;
			d.fqn = null;
			if (outer == null) d.fqn = (f.pkg().isEmpty() ? "" : f.pkg() + ".") + d.name;
		}
		boolean changed = true;
		while (changed) {
			changed = false;
			for (TypeDecl d : decls) {
				if (d.fqn != null) continue;
				TypeDecl outer = null;
				for (TypeDecl o : decls)
					if (o != d && o.start < d.start && o.end > d.start && (outer == null || o.start > outer.start)) outer = o;
				if (outer != null && outer.fqn != null) {
					d.parentFqn = outer.fqn;
					d.fqn = outer.fqn + "." + d.name;
					changed = true;
				}
			}
		}
		for (TypeDecl d : decls) {
			if (d.fqn == null) continue;
			BY_SIMPLE.computeIfAbsent(d.name, k -> new ArrayList<>()).add(d);
			BY_FQN.put(d.fqn, d);
		}
	}

	static List<SrcFile> controllerFiles() {
		List<SrcFile> list = new ArrayList<>();
		for (SrcFile f : FILES)
			if (f.pkg().startsWith(BASE_PKG) && f.skel().contains("@RestController")
					&& !f.skel().contains("@RestControllerAdvice"))
				list.add(f);
		list.sort(Comparator.comparingInt((SrcFile f) -> {
			String mod = f.pkg().length() > BASE_PKG.length() ? f.pkg().substring(BASE_PKG.length() + 1).split("\\.")[0] : "";
			int i = MODULE_ORDER.indexOf(mod);
			return i < 0 ? 999 : i;
		}).thenComparing(f -> f.pkg()).thenComparingInt(f -> {
			int i = CONTROLLER_ORDER.indexOf(fileBase(f.path()));
			return i < 0 ? 999 : i;
		}).thenComparing(f -> fileBase(f.path())));
		return list;
	}

	/** SecurityConfig.PUBLIC 와 ErpModule(URL→권한) 를 소스에서 읽는다 */
	static void loadSecurity() {
		PUBLIC_PATHS.clear();
		AUTH_RULES.clear();
		for (SrcFile f : FILES) {
			String name = fileBase(f.path());
			if (name.equals("SecurityConfig")) {
				Matcher m = Pattern.compile("PUBLIC\\s*=\\s*\\{([^}]*)\\}").matcher(f.text());
				if (m.find()) PUBLIC_PATHS.addAll(strings(m.group(1)));
			} else if (name.equals("ErpModule")) {
				TypeDecl d = BY_FQN.get(f.pkg() + ".ErpModule");
				if (d == null) continue;
				for (String c : enumConstantsRaw(d)) {
					Matcher m = Pattern.compile("^(\\w+)\\s*\\((.*)\\)$", Pattern.DOTALL).matcher(c.trim());
					if (!m.find()) continue;
					List<String> ss = strings(m.group(2));
					if (ss.isEmpty()) continue;
					AUTH_RULES.add(new AuthRule(m.group(1), ss.get(0), ss.subList(1, ss.size())));
				}
			}
		}
	}

	// ======================================================================
	// 컨트롤러 파싱
	// ======================================================================

	static final Pattern MAPPING = Pattern.compile("^(Get|Post|Put|Delete|Patch|Request)Mapping$");

	static Controller parseController(SrcFile f) {
		TypeDecl cls = null;
		for (TypeDecl d : BY_FQN.values())
			if (d.file == f && d.kind.equals("class") && d.parentFqn != null && d.parentFqn.equals(f.pkg())) cls = d;
		if (cls == null) return null;
		String ctrlName = cls.name;

		// 클래스 어노테이션 (package/import 이후 ~ class 선언 전)
		String head = f.text().substring(0, cls.start);
		Map<String, String> clsAnns = annotations(lastAnnotationBlock(head));
		String base = "";
		if (clsAnns.containsKey("RequestMapping")) {
			List<String> ps = mappingPaths(clsAnns.get("RequestMapping"));
			if (!ps.isEmpty()) base = ps.get(0);
		}
		String tag = strAttr(clsAnns.get("Tag"), "name");
		if (tag.isEmpty()) tag = ctrlName.replace("Controller", "");
		String ctrlDesc = firstSentence(cls.javadoc);
		String idPrefix = upperSnake(ctrlName.replace("Controller", ""));

		List<Endpoint> eps = new ArrayList<>();
		for (String[] member : members(cls)) {
			String jdoc = member[0], annText = member[1], sig = member[2];
			Map<String, String> anns = annotations(annText);
			String mapAnn = null;
			for (String k : anns.keySet()) if (MAPPING.matcher(k).matches()) mapAnn = k;
			if (mapAnn == null) continue;
			try {
				eps.add(parseEndpoint(f, ctrlName, tag, idPrefix + "-" + String.format("%02d", eps.size() + 1), base,
						mapAnn, anns, jdoc, sig));
			} catch (Exception e) {
				System.out.println("WARN " + ctrlName + " : " + sig.split("\\(")[0].trim() + " : " + e);
			}
		}
		return new Controller(ctrlName, tag, ctrlDesc, base, eps);
	}

	static Endpoint parseEndpoint(SrcFile f, String ctrl, String tag, String id, String base, String mapAnn,
			Map<String, String> anns, String jdoc, String sig) {
		String mapArgs = anns.get(mapAnn);
		String verb = mapAnn.replace("Mapping", "");
		String method = verb.equals("Request") ? requestMethod(mapArgs) : verb.toUpperCase();
		List<String> paths = mappingPaths(mapArgs);
		if (paths.isEmpty()) paths = List.of("");
		String url = joinPath(base, paths.get(0));
		String consumes = mediaType(rawAttr(mapArgs, "consumes"));

		// 시그니처: [modifiers] ReturnType name(params) [throws ...]
		int lp = sig.indexOf('(');
		int rp = matchParen(skeleton(sig), lp);
		String before = sig.substring(0, lp).trim();
		String paramsRaw = sig.substring(lp + 1, rp);
		Matcher sm = Pattern.compile("(?:(?:public|protected|private|static|final|synchronized)\\s+)*(.+?)\\s+(\\w+)$",
				Pattern.DOTALL).matcher(before);
		if (!sm.find()) throw new IllegalStateException("시그니처 해석 실패: " + before);
		String ret = sm.group(1).replaceAll("\\s+", " ").trim();
		String handler = ctrl + "#" + sm.group(2);

		String summary = strAttr(anns.get("Operation"), "summary");
		String desc = strAttr(anns.get("Operation"), "description");
		if (summary.isEmpty()) summary = firstSentence(jdoc);
		if (desc.isEmpty() && jdoc != null && !jdoc.isBlank() && !firstSentence(jdoc).equals(jdoc.trim())) desc = jdoc.trim();

		// 파라미터
		List<Param> params = new ArrayList<>();
		String bodyType = null;
		boolean bodyRequired = true;
		for (String part : splitTop(paramsRaw)) {
			part = part.trim();
			if (part.isEmpty()) continue;
			String annStr = leadingAnnotations(part);
			Map<String, String> pa = annotations(annStr);
			String rest = part.substring(annStr.length()).trim().replaceFirst("^final\\s+", "");
			Matcher tn = Pattern.compile("^(.+?)\\s+(\\w+)$", Pattern.DOTALL).matcher(rest);
			if (!tn.find()) continue;
			String rawType = tn.group(1).replaceAll("\\s+", " ").trim(), pName = tn.group(2);
			String type = qualify(rawType, f, null);
			String pDesc = hintFor(desc, pName);
			if (pa.containsKey("DateTimeFormat")) pDesc = join(pDesc, dateFormatHint(pa.get("DateTimeFormat"), type));
			pDesc = join(pDesc, enumHint(type));
			if (pa.containsKey("PathVariable")) {
				params.add(new Param("Path", nameAttr(pa.get("PathVariable"), pName), type, true, "", pDesc));
			} else if (pa.containsKey("RequestParam")) {
				String a = pa.get("RequestParam");
				String def = strAttr(a, "defaultValue");
				boolean req = !"false".equals(rawAttr(a, "required")) && def.isEmpty();
				params.add(new Param(consumes.startsWith("multipart") ? "Form" : "Query", nameAttr(a, pName), type,
						req, def, pDesc));
			} else if (pa.containsKey("RequestPart")) {
				String a = pa.get("RequestPart");
				params.add(new Param("Form", nameAttr(a, pName), type, !"false".equals(rawAttr(a, "required")), "",
						join(pDesc, type.contains("MultipartFile") ? "파일" : "")));
			} else if (pa.containsKey("RequestHeader")) {
				String a = pa.get("RequestHeader");
				params.add(new Param("Header", nameAttr(a, pName), type, !"false".equals(rawAttr(a, "required")),
						strAttr(a, "defaultValue"), pDesc));
			} else if (pa.containsKey("RequestBody")) {
				bodyType = type;
				bodyRequired = !"false".equals(rawAttr(pa.get("RequestBody"), "required"));
			} else if (pa.containsKey("AuthenticationPrincipal") || pa.containsKey("CurrentUser")
					|| rawType.matches(".*(HttpServlet\\w+|Principal|Authentication|Pageable|Model|BindingResult|Locale)$")) {
				// 서버 내부 주입 파라미터 — 문서 제외
			} else if (pa.containsKey("ModelAttribute") || isSimple(type)) {
				params.add(new Param("Query", pName, type, false, "", pDesc));
			}
		}
		if (bodyType != null && consumes.isEmpty()) consumes = "application/json";

		List<Field> bodyFields = bodyType == null ? List.of() : flattenTop(bodyType);

		// 응답
		int status = 200;
		String rs = anns.get("ResponseStatus");
		if (rs != null) {
			Matcher m = Pattern.compile("HttpStatus\\.(\\w+)").matcher(rs);
			if (m.find()) status = httpCode(m.group(1));
		}
		String retType = qualify(ret, f, null);
		String respKind;
		if (retType.startsWith("ResponseEntity<")) retType = genericArgs(retType).get(0);
		else if (retType.equals("ResponseEntity")) retType = "?";
		String rd = display(retType);
		List<Field> respFields = List.of();
		if (rd.equals("void") || rd.equals("Void")) {
			respKind = "NONE";
			retType = null;
		} else if (rd.matches("Resource|InputStreamResource|byte\\[\\]|StreamingResponseBody|\\?")) {
			respKind = "FILE";
		} else {
			respKind = "JSON";
			respFields = flattenTop(retType);
		}

		String auth = authOf(method, url);
		List<String> errors = errorCodes(method, auth, params, bodyType, respKind);
		Endpoint tmp = new Endpoint(id, tag, ctrl, handler, summary.isEmpty() ? guessName(method, url, retType, tag)
				: summary, desc, method, url, auth, consumes, params, bodyType, bodyRequired, bodyFields, retType,
				status, respKind, respFields, "", "", errors);
		return new Endpoint(tmp.id(), tag, ctrl, handler, tmp.name(), desc, method, url, auth, consumes, params,
				bodyType, bodyRequired, bodyFields, retType, status, respKind, respFields, requestExample(tmp),
				responseExample(tmp), errors);
	}

	/** 클래스 본문을 멤버 단위로 분리 → 메서드만 [javadoc, 어노테이션 텍스트, 시그니처] */
	static List<String[]> members(TypeDecl cls) {
		String body = cls.body;
		String skel = skeleton(body);
		List<String[]> out = new ArrayList<>();
		int segStart = 0, depth = 0, paren = 0;
		for (int i = 0; i < skel.length(); i++) {
			char c = skel.charAt(i);
			if (c == '(') paren++;
			else if (c == ')') paren--;
			else if (c == '{') {
				if (depth == 0 && paren == 0) {
					String seg = body.substring(segStart, i);
					String segSkel = skel.substring(segStart, i);
					int close = matchBrace(skel, i);
					addMember(out, seg, segSkel);
					segStart = close + 1;
					i = close;
					continue;
				}
				depth++;
			} else if (c == '}') depth--;
			else if (c == ';' && depth == 0 && paren == 0) segStart = i + 1;
		}
		return out;
	}

	static void addMember(List<String[]> out, String seg, String segSkel) {
		if (!segSkel.contains("(")) return; // 중첩 타입/초기화 블록
		// 어노테이션 영역과 시그니처 분리 (skel 기준으로 위치 계산)
		int i = 0, annEnd = 0;
		while (true) {
			i = skipWs(segSkel, i);
			if (i < segSkel.length() && segSkel.charAt(i) == '@') {
				Matcher m = Pattern.compile("@[\\w.]+").matcher(segSkel);
				if (!m.find(i) || m.start() != i) break;
				i = skipWs(segSkel, m.end());
				if (i < segSkel.length() && segSkel.charAt(i) == '(') i = matchParen(segSkel, i) + 1;
				annEnd = i;
			} else break;
		}
		String annText = seg.substring(0, annEnd);
		String sig = seg.substring(annEnd).trim();
		if (sig.matches("(?s).*\\b(class|record|enum|interface)\\b.*") && !sig.contains("(")) return;
		String jdoc = "";
		Matcher jm = Pattern.compile("/\\*\\*(.*?)\\*/", Pattern.DOTALL).matcher(seg);
		while (jm.find()) jdoc = cleanJavadoc(jm.group(1));
		out.add(new String[] { jdoc, stripComments(annText), stripComments(sig) });
	}

	// ======================================================================
	// 타입 해석 / DTO 평탄화
	// ======================================================================

	/** 타입 문자열 안의 식별자를 문맥(file/선언 타입) 기준 FQN 으로 바꾼다 */
	static String qualify(String type, SrcFile ctx, TypeDecl owner) {
		Matcher m = Pattern.compile("[A-Za-z_][\\w.]*").matcher(type);
		StringBuilder sb = new StringBuilder();
		while (m.find()) {
			String tok = m.group();
			String rep = tok;
			if (owner == null || !owner.typeParams.contains(tok)) {
				TypeDecl d = resolve(tok, ctx, owner);
				if (d != null) rep = d.fqn;
			}
			m.appendReplacement(sb, Matcher.quoteReplacement(rep));
		}
		m.appendTail(sb);
		return sb.toString();
	}

	static TypeDecl resolve(String name, SrcFile ctx, TypeDecl owner) {
		if (BY_FQN.containsKey(name)) return BY_FQN.get(name);
		String simple = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1) : name;
		List<TypeDecl> cands = BY_SIMPLE.get(simple);
		if (cands == null || cands.isEmpty()) return null;
		if (name.contains(".")) {
			for (TypeDecl d : cands) if (d.fqn.endsWith("." + name)) return d;
		}
		if (cands.size() == 1) return cands.get(0);
		if (ctx == null) return cands.get(0);
		// 1) 같은 바깥 타입 / 같은 파일
		if (owner != null)
			for (TypeDecl d : cands) if (Objects.equals(d.parentFqn, owner.parentFqn) || Objects.equals(d.parentFqn, owner.fqn)) return d;
		for (TypeDecl d : cands) if (d.file == ctx) return d;
		// 2) 명시 import
		for (String imp : ctx.imports()) {
			if (imp.endsWith(".*")) continue;
			for (TypeDecl d : cands) if (d.fqn.equals(imp)) return d;
		}
		// 3) 와일드카드 import
		for (String imp : ctx.imports()) {
			if (!imp.endsWith(".*")) continue;
			String p = imp.substring(0, imp.length() - 2);
			for (TypeDecl d : cands) if (p.equals(d.parentFqn)) return d;
		}
		// 4) 같은 패키지
		for (TypeDecl d : cands) if (d.file.pkg().equals(ctx.pkg())) return d;
		return cands.get(0);
	}

	/** DTO 의 필드 목록 (FQN 타입, 제네릭 치환 적용) */
	static List<Comp> comps(TypeDecl d, List<String> typeArgs) {
		List<Comp> out = new ArrayList<>();
		if (d.kind.equals("record")) {
			for (String part : splitTop(d.header)) {
				String inline = "";
				Matcher jm = Pattern.compile("/\\*\\*(.*?)\\*/", Pattern.DOTALL).matcher(part);
				while (jm.find()) inline = cleanJavadoc(jm.group(1));
				part = stripComments(part).trim();
				if (part.isEmpty()) continue;
				String annStr = leadingAnnotations(part);
				String rest = part.substring(annStr.length()).trim();
				Matcher tn = Pattern.compile("^(.+?)\\s+(\\w+)$", Pattern.DOTALL).matcher(rest);
				if (!tn.find()) continue;
				Map<String, String> anns = resolveConstants(annotations(annStr), d);
				// 제네릭 안의 type-use 어노테이션 (Set<@Min(1) Integer>) → 요소 제약
				Map<String, String> elemAnns = resolveConstants(annotations(tn.group(1)), d);
				if (!elemAnns.isEmpty()) anns.put("__elem", validText(elemAnns, "Object"));
				out.add(new Comp(tn.group(2), substitute(qualify(normType(tn.group(1)), d.file, d), d, typeArgs),
						anns, inline.isEmpty() ? hintFor(d.javadoc, tn.group(2)) : inline));
			}
		} else if (d.kind.equals("class")) {
			// 클래스 DTO: 인스턴스 필드 (static 제외)
			String skel = skeleton(d.body);
			int depth = 0, segStart = 0;
			for (int i = 0; i < skel.length(); i++) {
				char c = skel.charAt(i);
				if (c == '{') {
					if (depth == 0) segStart = -1;
					depth++;
				} else if (c == '}') {
					depth--;
					if (depth == 0) segStart = i + 1;
				} else if (c == ';' && depth == 0) {
					if (segStart >= 0) {
						String seg = d.body.substring(segStart, i);
						String jd = "";
						Matcher jm = Pattern.compile("/\\*\\*(.*?)\\*/", Pattern.DOTALL).matcher(seg);
						while (jm.find()) jd = cleanJavadoc(jm.group(1));
						String s = stripComments(seg).trim();
						String annStr = leadingAnnotations(s);
						String rest = s.substring(annStr.length()).trim();
						if (!rest.contains("static") && !rest.contains("(")) {
							rest = rest.replaceAll("=.*$", "").trim();
							Matcher fm = Pattern.compile("^(?:(?:private|protected|public|final|transient|volatile)\\s+)*(.+?)\\s+(\\w+)$",
									Pattern.DOTALL).matcher(rest);
							if (fm.find() && !rest.startsWith("import") && !rest.startsWith("package"))
								out.add(new Comp(fm.group(2),
										substitute(qualify(normType(fm.group(1)), d.file, d), d, typeArgs),
										annotations(annStr), jd.isEmpty() ? hintFor(d.javadoc, fm.group(2)) : jd));
						}
					}
					segStart = i + 1;
				}
			}
		}
		return out;
	}

	/** 어노테이션 인자의 상수 참조(regexp = HOLE_TYPE)를 같은 파일의 static final 리터럴 값으로 치환 */
	static Map<String, String> resolveConstants(Map<String, String> anns, TypeDecl d) {
		Map<String, String> out = new LinkedHashMap<>();
		for (var en : anns.entrySet()) {
			Matcher m = Pattern.compile("(=\\s*|^\\s*)(?:\\w+\\.)?([A-Z][A-Z0-9_]+)\\b(?!\\s*\\()").matcher(en.getValue());
			StringBuilder sb = new StringBuilder();
			while (m.find()) {
				String v = constValue(m.group(2), d.file);
				m.appendReplacement(sb, Matcher.quoteReplacement(v == null ? m.group() : m.group(1) + v));
			}
			m.appendTail(sb);
			out.put(en.getKey(), sb.toString());
		}
		return out;
	}

	static String constValue(String name, SrcFile f) {
		Matcher m = Pattern.compile("static\\s+final\\s+[\\w<>]+\\s+" + name + "\\s*=\\s*([^;]+);").matcher(f.text());
		if (!m.find()) return null;
		String v = m.group(1).trim();
		List<String> ss = strings(v);
		if (!ss.isEmpty()) {
			// 리터럴로 다시 감싸서 strAttr 로 읽히게 함
			String joined = String.join("", ss);
			return "\"" + joined.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
		}
		return v.matches("-?[\\d.]+[LlDdFf]?") ? v : null;
	}

	static String substitute(String type, TypeDecl d, List<String> args) {
		if (args == null || d.typeParams.isEmpty()) return type;
		String t = type;
		for (int i = 0; i < d.typeParams.size() && i < args.size(); i++)
			t = t.replaceAll("\\b" + Pattern.quote(d.typeParams.get(i)) + "\\b", Matcher.quoteReplacement(args.get(i)));
		return t;
	}

	/** 최상위 타입 평탄화: List&lt;X&gt; → "[]." 접두, DTO → 필드, 단순 타입 → 빈 목록 */
	static List<Field> flattenTop(String type) {
		List<Field> out = new ArrayList<>();
		String elem = collectionElem(type);
		if (elem != null) {
			out.add(new Field("[]", type, true, "", "배열"));
			flatten(elem, "[].", 1, new ArrayDeque<>(), out);
		} else flatten(type, "", 0, new ArrayDeque<>(), out);
		return out;
	}

	static void flatten(String type, String prefix, int depth, Deque<String> stack, List<Field> out) {
		TypeDecl d = dtoDecl(type);
		if (d == null || stack.contains(d.fqn) || depth > MAX_DEPTH) return;
		stack.push(d.fqn);
		for (Comp c : comps(d, genericArgsOrNull(type))) {
			out.add(new Field(prefix + c.name(), c.type(), isRequired(c.anns()), validText(c.anns(), c.type()),
					join(c.desc(), enumHint(c.type()))));
			String elem = collectionElem(c.type());
			if (elem != null) flatten(elem, prefix + c.name() + "[].", depth + 1, stack, out);
			else flatten(c.type(), prefix + c.name() + ".", depth + 1, stack, out);
		}
		stack.pop();
	}

	/** record/class DTO 선언 (enum, JDK 타입이면 null) */
	static TypeDecl dtoDecl(String type) {
		String raw = rawName(type);
		TypeDecl d = BY_FQN.get(raw);
		if (d == null || d.isEnum() || d.kind.equals("interface")) return null;
		return d;
	}

	static String collectionElem(String type) {
		String t = type.trim();
		if (t.endsWith("[]") && !t.equals("byte[]")) return t.substring(0, t.length() - 2);
		String raw = display(rawName(t));
		if (raw.matches("List|Set|Collection|Iterable|SortedSet|LinkedHashSet|ArrayList|Page|Slice")) {
			List<String> a = genericArgsOrNull(t);
			return a == null || a.isEmpty() ? "Object" : a.get(0);
		}
		return null;
	}

	static List<String> genericArgsOrNull(String type) {
		return type.contains("<") ? genericArgs(type) : null;
	}

	static List<String> genericArgs(String type) {
		int lt = type.indexOf('<');
		int gt = matchAngle(type, lt);
		List<String> out = new ArrayList<>();
		for (String s : splitTop(type.substring(lt + 1, gt))) out.add(s.trim());
		return out;
	}

	static String rawName(String type) {
		String t = type.trim();
		int lt = t.indexOf('<');
		return lt >= 0 ? t.substring(0, lt).trim() : t;
	}

	/** FQN 을 제거한 표시용 타입명 (com.golf.erp.member.MemberDtos.MemberResponse → MemberResponse) */
	static String display(String type) {
		if (type == null) return "";
		return type.replaceAll("\\b(?:[a-z_]\\w*\\.)+(?:[A-Z]\\w*\\.)*([A-Z]\\w*)", "$1")
				.replaceAll("\\b(?:[A-Z]\\w*\\.)+([A-Z]\\w*)", "$1");
	}

	static boolean isSimple(String type) {
		String t = display(type);
		if (t.matches("String|int|Integer|long|Long|short|Short|byte|Byte|double|Double|float|Float|BigDecimal|BigInteger|boolean|Boolean|LocalDate|LocalDateTime|LocalTime|Instant|OffsetDateTime|ZonedDateTime|YearMonth|UUID|char|Character"))
			return true;
		TypeDecl d = BY_FQN.get(rawName(type));
		return d != null && d.isEnum();
	}

	static String normType(String t) {
		return t.replaceAll("@[\\w.]+(?:\\([^)]*\\))?\\s*", "").replaceAll("\\s+", " ").replaceAll("\\s*([<>,])\\s*", "$1").replace(",", ", ").trim();
	}

	// ======================================================================
	// enum / 제약조건 / 설명
	// ======================================================================

	static List<String> enumConstantsRaw(TypeDecl d) {
		String skel = skeleton(d.body);
		int end = skel.length(), depth = 0;
		for (int i = 0; i < skel.length(); i++) {
			char c = skel.charAt(i);
			if (c == '(' || c == '{') depth++;
			else if (c == ')' || c == '}') depth--;
			else if (c == ';' && depth == 0) { end = i; break; }
		}
		List<String> out = new ArrayList<>();
		for (String s : splitTop(stripComments(d.body.substring(0, end)))) {
			s = s.trim().replaceAll("^@\\w+(\\([^)]*\\))?\\s*", "");
			if (s.matches("(?s)[A-Z][A-Z0-9_]*.*")) out.add(s);
		}
		return out;
	}

	static List<String> enumValues(String type) {
		TypeDecl d = BY_FQN.get(rawName(type));
		if (d == null || !d.isEnum()) return List.of();
		List<String> out = new ArrayList<>();
		for (String c : enumConstantsRaw(d)) {
			Matcher m = Pattern.compile("^(\\w+)").matcher(c);
			if (m.find()) out.add(m.group(1));
		}
		return out;
	}

	static String enumHint(String type) {
		String elem = collectionElem(type);
		List<String> vs = enumValues(elem != null ? elem : type);
		return vs.isEmpty() ? "" : String.join(" | ", vs);
	}

	static boolean isRequired(Map<String, String> anns) {
		return anns.containsKey("NotNull") || anns.containsKey("NotBlank") || anns.containsKey("NotEmpty");
	}

	static String validText(Map<String, String> anns, String type) {
		List<String> v = new ArrayList<>();
		boolean coll = collectionElem(type) != null;
		if (anns.containsKey("NotBlank")) v.add("공백 불가");
		if (anns.containsKey("NotEmpty")) v.add(coll ? "1개 이상" : "빈 값 불가");
		if (anns.containsKey("Size")) {
			String a = anns.get("Size");
			String mn = rawAttr(a, "min"), mx = rawAttr(a, "max");
			String unit = coll ? "개" : "자";
			if (!mn.isEmpty() && !mx.isEmpty()) v.add(mn + "~" + mx + unit);
			else if (!mx.isEmpty()) v.add("최대 " + mx + unit);
			else if (!mn.isEmpty()) v.add("최소 " + mn + unit);
		}
		for (String k : List.of("Min", "DecimalMin")) if (anns.containsKey(k)) v.add("≥ " + valueAttr(anns.get(k)));
		for (String k : List.of("Max", "DecimalMax")) if (anns.containsKey(k)) v.add("≤ " + valueAttr(anns.get(k)));
		if (anns.containsKey("Positive")) v.add("> 0");
		if (anns.containsKey("PositiveOrZero")) v.add("≥ 0");
		if (anns.containsKey("Negative")) v.add("< 0");
		if (anns.containsKey("NegativeOrZero")) v.add("≤ 0");
		if (anns.containsKey("Digits")) {
			String a = anns.get("Digits");
			v.add("정수 " + rawAttr(a, "integer") + "자리, 소수 " + rawAttr(a, "fraction") + "자리");
		}
		if (anns.containsKey("Email")) v.add("이메일 형식");
		if (anns.containsKey("Past")) v.add("과거 일자");
		if (anns.containsKey("PastOrPresent")) v.add("현재 이전");
		if (anns.containsKey("Future")) v.add("미래 일자");
		if (anns.containsKey("FutureOrPresent")) v.add("현재 이후");
		if (anns.containsKey("Pattern")) v.add("형식 " + strAttr(anns.get("Pattern"), "regexp"));
		if (anns.containsKey("Valid") && dtoDecl(coll ? collectionElem(type) : type) != null) v.add("하위 항목 검증");
		if (anns.containsKey("__elem") && !anns.get("__elem").isEmpty()) v.add("요소 " + anns.get("__elem"));
		return String.join(", ", v);
	}

	/** 설명 문장에서 "name: 설명" / "name 는 설명" 형태의 힌트 추출 */
	static String hintFor(String text, String name) {
		if (text == null || text.isBlank()) return "";
		String t = text.replace('\n', ' ');
		Matcher m = Pattern.compile("(?<![\\w.])" + Pattern.quote(name)
				+ "(?:\\s*/\\s*\\w+)*\\s*[:：]\\s*(.+?)(?=\\s*(?:[,.;]?\\s+[\\w/]+\\s*[:：]|\\.\\s|\\.$|$))").matcher(t);
		if (m.find()) return m.group(1).trim().replaceAll("[,.]$", "");
		m = Pattern.compile("(?<![\\w.])" + Pattern.quote(name) + "(?:\\(\\w+\\))?\\s*(?:은|는|이|가|을|를|:)?\\s+([^.,;]*(?:생략|비우면|필수|기본|null)[^.,;]*)")
				.matcher(t);
		if (m.find()) return m.group(1).trim().replaceAll("[,.]$", "");
		return "";
	}

	static String dateFormatHint(String args, String type) {
		String iso = rawAttr(args, "iso");
		if (iso.endsWith("DATE_TIME")) return "yyyy-MM-ddTHH:mm:ss";
		if (iso.endsWith("TIME")) return "HH:mm:ss";
		if (iso.endsWith("DATE")) return "yyyy-MM-dd";
		String p = strAttr(args, "pattern");
		return p.isEmpty() ? "" : p;
	}

	// ======================================================================
	// 권한 / 오류 / 상태
	// ======================================================================

	static String authOf(String method, String url) {
		for (String p : PUBLIC_PATHS) if (antMatch(p, url)) return "불필요 (공개)";
		for (AuthRule r : AUTH_RULES)
			for (String p : r.patterns())
				if (antMatch(p, url))
					return method.equals("GET") ? r.code() + "_READ 또는 _WRITE" : r.code() + "_WRITE";
		return "로그인 (모든 직원)";
	}

	static boolean isPublic(Endpoint e) { return e.auth().startsWith("불필요"); }

	static boolean antMatch(String pattern, String path) {
		StringBuilder rx = new StringBuilder();
		for (int i = 0; i < pattern.length(); i++) {
			if (pattern.startsWith("/**", i)) {
				rx.append("(?:/.*)?");
				i += 2;
			} else if (pattern.startsWith("**", i)) {
				rx.append(".*");
				i += 1;
			} else if (pattern.charAt(i) == '*') rx.append("[^/]*");
			else rx.append(Pattern.quote(String.valueOf(pattern.charAt(i))));
		}
		return path.matches(rx.toString());
	}

	static List<String> errorCodes(String method, String auth, List<Param> params, String bodyType, String respKind) {
		List<String> e = new ArrayList<>();
		if (bodyType != null || !params.isEmpty()) e.add("400 요청 값 오류");
		if (!auth.startsWith("불필요")) {
			e.add("401 인증 필요/토큰 만료");
			if (!auth.startsWith("로그인")) e.add("403 권한 없음");
		} else if (bodyType != null) e.add("401 인증 실패");
		if (params.stream().anyMatch(p -> p.loc().equals("Path")) || respKind.equals("FILE")) e.add("404 대상 없음");
		if (!method.equals("GET")) e.add("409 상태·중복·동시수정 충돌");
		return e;
	}

	static int httpCode(String name) {
		return switch (name) {
		case "OK" -> 200;
		case "CREATED" -> 201;
		case "ACCEPTED" -> 202;
		case "NO_CONTENT" -> 204;
		case "RESET_CONTENT" -> 205;
		default -> 200;
		};
	}

	static String statusLabel(int code) {
		return switch (code) {
		case 200 -> "200 OK";
		case 201 -> "201 Created";
		case 202 -> "202 Accepted";
		case 204 -> "204 No Content";
		default -> String.valueOf(code);
		};
	}

	static String guessName(String method, String url, String retType, String tag) {
		String last = url.replaceAll("/$", "");
		last = last.substring(last.lastIndexOf('/') + 1);
		boolean byId = last.startsWith("{");
		boolean list = retType != null && (display(retType).startsWith("PageResult") || collectionElem(retType) != null);
		return switch (method) {
		case "GET" -> tag + (byId ? " 상세" : list ? " 목록" : " 조회" + (last.isEmpty() ? "" : " (" + last + ")"));
		case "POST" -> tag + (byId || url.endsWith("}") ? " 처리" : last.matches("[a-z-]+") && !url.matches(".*/api/[a-z-]+$")
				? " " + last : " 등록");
		case "PUT" -> tag + " 수정";
		case "PATCH" -> tag + " 변경" + (byId ? "" : " (" + last + ")");
		case "DELETE" -> tag + " 삭제";
		default -> tag;
		};
	}

	// ======================================================================
	// 셀 텍스트 (목록형)
	// ======================================================================

	static String headerText(Endpoint e) {
		StringBuilder sb = new StringBuilder();
		if (!isPublic(e)) sb.append("Authorization : Bearer {accessToken} (필수)\n");
		if (!e.consumes().isEmpty()) sb.append("Content-Type : ").append(e.consumes()).append("\n");
		for (Param p : e.params()) if (p.loc().equals("Header")) sb.append(paramLine(p)).append("\n");
		return sb.toString().trim();
	}

	static String paramText(Endpoint e, String... locs) {
		List<String> ls = List.of(locs);
		StringBuilder sb = new StringBuilder();
		for (Param p : e.params()) if (ls.contains(p.loc())) sb.append(paramLine(p)).append("\n");
		return sb.toString().trim();
	}

	static String paramLine(Param p) {
		return p.name() + " : " + display(p.type()) + (p.required() ? " (필수)" : " (선택")
				+ (p.required() ? "" : (p.defVal().isEmpty() ? ")" : ", 기본 " + p.defVal() + ")"))
				+ (p.desc().isEmpty() ? "" : " - " + p.desc());
	}

	static String bodyText(Endpoint e) {
		if (e.bodyType() == null) return "";
		StringBuilder sb = new StringBuilder("[" + display(e.bodyType()) + "]" + (e.bodyRequired() ? "" : " (본문 선택)") + "\n");
		for (Field f : e.bodyFields()) sb.append(fieldLine(f)).append("\n");
		return sb.toString().trim();
	}

	static String respText(Endpoint e) {
		return switch (e.respKind()) {
		case "NONE" -> "없음";
		case "FILE" -> "파일 바이너리 (Content-Type: 파일 MIME, Content-Disposition)";
		default -> {
			StringBuilder sb = new StringBuilder("[" + display(e.returnType()) + "]\n");
			for (Field f : e.respFields()) sb.append(fieldLine(f)).append("\n");
			yield sb.toString().trim();
		}
		};
	}

	static String statusText(Endpoint e) {
		return statusLabel(e.status()) + "\n\n오류:\n" + String.join("\n", e.errors());
	}

	static String fieldLine(Field f) {
		return f.name() + " : " + display(f.type()) + (f.required() ? " (필수)" : "")
				+ (f.valid().isEmpty() ? "" : " [" + f.valid() + "]") + (f.desc().isEmpty() ? "" : " - " + f.desc());
	}

	// ======================================================================
	// 예시 JSON
	// ======================================================================

	static String requestExample(Endpoint e) {
		StringBuilder sb = new StringBuilder();
		String url = e.url();
		for (Param p : e.params())
			if (p.loc().equals("Path")) url = url.replace("{" + p.name() + "}", String.valueOf(sampleScalar(p.type(), p.name(), true)));
		sb.append(e.method()).append(" ").append(url);
		List<Param> q = e.params().stream().filter(p -> p.loc().equals("Query") && (p.required() || !p.defVal().isEmpty())).toList();
		if (!q.isEmpty()) {
			sb.append('?');
			for (int i = 0; i < q.size(); i++) {
				Param p = q.get(i);
				if (i > 0) sb.append('&');
				sb.append(p.name()).append('=')
						.append(p.defVal().isEmpty() ? String.valueOf(sampleScalar(p.type(), p.name(), true)) : p.defVal());
			}
		}
		sb.append('\n');
		if (!isPublic(e)) sb.append("Authorization: Bearer {accessToken}\n");
		if (e.consumes().startsWith("multipart")) {
			sb.append("Content-Type: multipart/form-data\n\n");
			for (Param p : e.params())
				if (p.loc().equals("Form"))
					sb.append(p.name()).append(" = ").append(p.type().contains("MultipartFile") ? "(파일)" : sampleScalar(p.type(), p.name(), true)).append('\n');
		} else if (e.bodyType() != null) {
			sb.append("Content-Type: application/json\n\n");
			sb.append(toJson(sample(e.bodyType(), "", 0, new ArrayDeque<>()), 0));
		}
		return clip(sb.toString().trim());
	}

	static String responseExample(Endpoint e) {
		return switch (e.respKind()) {
		case "NONE" -> "HTTP/1.1 " + statusLabel(e.status()) + "\n(본문 없음)";
		case "FILE" -> "HTTP/1.1 200 OK\nContent-Type: application/octet-stream\nContent-Disposition: attachment; filename*=UTF-8''...\n\n(파일 바이너리)";
		default -> clip("HTTP/1.1 " + statusLabel(e.status()) + "\n\n"
				+ toJson(sample(e.returnType(), "", 0, new ArrayDeque<>()), 0));
		};
	}

	/** 예시 값 생성: Map(객체) / List(배열) / 그 외 스칼라 */
	static Object sample(String type, String fieldName, int depth, Deque<String> stack) {
		String t = type.trim();
		String elem = collectionElem(t);
		if (elem != null) {
			if (depth > MAX_DEPTH) return new ArrayList<>();
			List<Object> l = new ArrayList<>();
			l.add(sample(elem, fieldName, depth + 1, stack));
			return l;
		}
		String raw = display(rawName(t));
		if (raw.matches("Map|HashMap|LinkedHashMap|EnumMap|SortedMap|TreeMap")) {
			Map<String, Object> m = new LinkedHashMap<>();
			List<String> a = genericArgsOrNull(t);
			if (a != null && a.size() == 2) {
				List<String> ev = enumValues(a.get(0));
				m.put(ev.isEmpty() ? "key" : ev.get(0), sample(a.get(1), "", depth + 1, stack));
			}
			return m;
		}
		TypeDecl d = dtoDecl(t);
		if (d != null) {
			Map<String, Object> m = new LinkedHashMap<>();
			if (stack.contains(d.fqn) || depth > MAX_DEPTH) return m;
			stack.push(d.fqn);
			for (Comp c : comps(d, genericArgsOrNull(t))) m.put(c.name(), sample(c.type(), c.name(), depth + 1, stack));
			stack.pop();
			return m;
		}
		return sampleScalar(t, fieldName, false);
	}

	/** 스칼라 예시. raw=true 면 URL 용(따옴표 없는) 값 */
	static Object sampleScalar(String type, String name, boolean raw) {
		String t = display(type);
		String n = name == null ? "" : name;
		String ln = n.toLowerCase();
		List<String> ev = enumValues(type);
		String s;
		if (!ev.isEmpty()) s = ev.get(0);
		else if (t.matches("int|Integer|short|Short|byte|Byte")) {
			if (ln.equals("page")) return 0;
			if (ln.equals("size")) return 20;
			return ln.contains("count") || ln.contains("quantity") || ln.equals("year") ? (ln.equals("year") ? 2026 : 1) : 1;
		} else if (t.matches("long|Long|BigInteger")) return 1;
		else if (t.matches("double|Double|float|Float|BigDecimal"))
			return ln.matches(".*(amount|price|fee|total|cost|salary|pay|balance).*") ? new Num("10000") : new Num("1.0");
		else if (t.matches("boolean|Boolean")) return ln.equals("inline") ? false : true;
		else if (t.equals("LocalDateTime")) s = "2026-01-01T09:00:00";
		else if (t.equals("LocalDate"))
			s = ln.equals("to") || ln.startsWith("todate") || ln.contains("end") ? "2026-01-31" : "2026-01-01";
		else if (t.equals("LocalTime") && (ln.startsWith("last") || ln.startsWith("end"))) s = "18:00:00";
		else if (t.equals("LocalTime")) s = "07:00:00";
		else if (t.matches("Instant|OffsetDateTime|ZonedDateTime")) s = "2026-01-01T00:00:00Z";
		else if (t.equals("YearMonth")) s = "2026-01";
		else if (t.equals("UUID")) s = "00000000-0000-0000-0000-000000000000";
		else if (t.equals("String")) {
			if (ln.contains("email")) s = "user@example.com";
			else if (ln.contains("phone") || ln.contains("mobile") || ln.contains("tel")) s = "010-1234-5678";
			else if (ln.equals("password") || ln.endsWith("password")) s = "P@ssw0rd!";
			else if (ln.endsWith("date")) s = "2026-01-01";
			else if (ln.endsWith("time")) s = "07:00";
			else if (ln.endsWith("token")) s = "eyJhbGciOi...";
			else if (ln.endsWith("color")) s = "#1F3864";
			else s = n.isEmpty() ? "string" : n;
		} else if (t.equals("Object") || t.equals("JsonNode")) return new LinkedHashMap<>();
		else s = "string";
		return raw ? s : new Str(s);
	}

	record Str(String v) {}

	record Num(String v) {}

	static String toJson(Object o, int ind) {
		String pad = "  ".repeat(ind + 1), end = "  ".repeat(ind);
		if (o instanceof Map<?, ?> m) {
			if (m.isEmpty()) return "{}";
			StringBuilder sb = new StringBuilder("{\n");
			int i = 0;
			for (var en : m.entrySet()) {
				sb.append(pad).append('"').append(en.getKey()).append("\": ").append(toJson(en.getValue(), ind + 1));
				sb.append(++i < m.size() ? ",\n" : "\n");
			}
			return sb.append(end).append('}').toString();
		}
		if (o instanceof List<?> l) {
			if (l.isEmpty()) return "[]";
			StringBuilder sb = new StringBuilder("[\n");
			for (int i = 0; i < l.size(); i++)
				sb.append(pad).append(toJson(l.get(i), ind + 1)).append(i + 1 < l.size() ? ",\n" : "\n");
			return sb.append(end).append(']').toString();
		}
		if (o instanceof Str s) return "\"" + s.v().replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
		if (o instanceof Num n) return n.v();
		if (o instanceof String s) return "\"" + s + "\"";
		return String.valueOf(o);
	}

	// ======================================================================
	// 공통 사항 시트
	// ======================================================================

	static XSheet commonSheet() {
		XSheet s = new XSheet("공통", new int[] { 24, 110 });
		s.add(XRow.of(S_TITLE, "golf-be-erp API 공통 사항", "").merge("A:B"));
		String[][] rows = {
				{ "Base URL", "http(s)://{host}:{port}  (모든 업무 API 는 /api 로 시작)" },
				{ "인증", "Authorization: Bearer {accessToken}\n"
						+ "POST /api/auth/login 으로 accessToken·refreshToken 발급, 만료 시 POST /api/auth/refresh\n"
						+ "인증 불필요 경로: " + String.join(", ", PUBLIC_PATHS) },
				{ "권한", "URL → 모듈(ErpModule) 로 매핑, GET 은 {모듈}_READ 또는 {모듈}_WRITE, 그 밖의 메서드는 {모듈}_WRITE 필요\n"
						+ "admin_user.role = ADMIN 은 모든 API 허용 / 모듈에 등록되지 않은 /api 경로는 로그인만 되어 있으면 허용" },
				{ "모듈 권한 코드", authTable() },
				{ "요청 형식", "Content-Type: application/json (UTF-8), 파일 업로드는 multipart/form-data\n"
						+ "날짜 yyyy-MM-dd, 일시 yyyy-MM-ddTHH:mm:ss, 시각 HH:mm:ss (Asia/Seoul)" },
				{ "응답 형식", "래퍼 없이 반환 객체를 그대로 JSON 으로 응답한다.\n"
						+ "등록은 201 Created, 본문 없는 처리는 204 No Content, 그 밖에는 200 OK" },
				{ "목록(페이지) 응답", "PageResult: { \"items\": [...], \"page\": 0, \"size\": 20, \"total\": 123 }\n"
						+ "요청 파라미터 page(0부터, 기본 0), size(기본 20)" },
				{ "오류 응답", "{\n  \"timestamp\": \"2026-01-01T00:00:00Z\",\n  \"status\": 409,\n  \"message\": \"오류 메시지\"\n}" },
				{ "오류 상태 코드", "400 요청 값/형식 오류 (Bean Validation, 필수 파라미터 누락, 타입 불일치)\n"
						+ "401 인증 필요 (토큰 없음·만료·비활성 계정) / 로그인 실패\n403 권한 없음\n404 대상 없음 / 경로 없음\n"
						+ "405 지원하지 않는 메서드\n409 상태 전이 불가·중복·동시 수정(@Version)·DB 제약 위반\n"
						+ "413 업로드 용량 초과 (파일당 20MB, 요청당 100MB)\n500 서버 내부 오류" },
				{ "생성 기준", "소스 자동 파싱 (tools/GenApiDoc.java). 상세 스키마는 /swagger-ui.html 참고" } };
		for (String[] r : rows) s.add(XRow.of(S_BODY, r).style(0, S_LABEL));
		return s;
	}

	static String authTable() {
		StringBuilder sb = new StringBuilder();
		for (AuthRule r : AUTH_RULES)
			sb.append(r.code()).append(" (").append(r.label()).append(") : ").append(String.join(", ", r.patterns())).append('\n');
		return sb.toString().trim();
	}

	// ======================================================================
	// 문자열/어노테이션 헬퍼
	// ======================================================================

	/** 주석과 문자열/문자 리터럴 내용을 공백으로 치환한 같은 길이 문자열 (구조 파싱용) */
	static String skeleton(String s) {
		char[] c = s.toCharArray();
		int n = c.length;
		for (int i = 0; i < n; i++) {
			if (c[i] == '/' && i + 1 < n && c[i + 1] == '/') {
				while (i < n && c[i] != '\n') c[i++] = ' ';
			} else if (c[i] == '/' && i + 1 < n && c[i + 1] == '*') {
				c[i] = c[i + 1] = ' ';
				i += 2;
				while (i < n && !(c[i] == '*' && i + 1 < n && c[i + 1] == '/')) {
					if (c[i] != '\n') c[i] = ' ';
					i++;
				}
				if (i < n) c[i] = ' ';
				if (i + 1 < n) c[++i] = ' ';
			} else if (c[i] == '"' && i + 2 < n && c[i + 1] == '"' && c[i + 2] == '"') {
				i += 3;
				while (i < n && !(c[i] == '"' && i + 2 < n && c[i + 1] == '"' && c[i + 2] == '"')) {
					if (c[i] != '\n') c[i] = ' ';
					i++;
				}
				i += 2;
			} else if (c[i] == '"' || c[i] == '\'') {
				char q = c[i++];
				while (i < n && c[i] != q) {
					if (c[i] == '\\' && i + 1 < n) c[i++] = ' ';
					if (c[i] != '\n') c[i] = ' ';
					i++;
				}
			}
		}
		return new String(c);
	}

	/** 주석 제거 (문자열 리터럴 안의 // 는 보존) */
	static String stripComments(String s) {
		String sk = skeleton(s);
		StringBuilder sb = new StringBuilder(s.length());
		int n = s.length();
		for (int i = 0; i < n; i++) {
			char c = s.charAt(i);
			if (c == '/' && i + 1 < n && sk.charAt(i) == ' ' && (s.charAt(i + 1) == '/' || s.charAt(i + 1) == '*')
					&& !inString(s, sk, i)) {
				boolean line = s.charAt(i + 1) == '/';
				int j = line ? s.indexOf('\n', i) : s.indexOf("*/", i + 2);
				if (j < 0) j = n;
				else if (!line) j += 2;
				sb.append(' ');
				i = j - 1;
				continue;
			}
			sb.append(c);
		}
		return sb.toString();
	}

	/** skeleton 에서 공백 처리된 위치가 문자열 내부인지 (직전 비공백 skeleton 문자가 여는 따옴표인지로 판단) */
	static boolean inString(String s, String sk, int i) {
		int q = 0;
		for (int k = 0; k < i; k++) if (sk.charAt(k) == '"' ) q++;
		return q % 2 == 1;
	}

	static String javadocBefore(SrcFile f, int declStart) {
		String skel = f.skel();
		int i = declStart - 1;
		// 선언 앞의 수식어/어노테이션 영역 시작점 = 직전 ; { } 이후
		while (i >= 0 && ";{}".indexOf(skel.charAt(i)) < 0) i--;
		// 어노테이션 인자 안의 { } 는 건너뜀
		String seg = f.text().substring(i + 1, declStart);
		Matcher m = Pattern.compile("/\\*\\*(.*?)\\*/", Pattern.DOTALL).matcher(seg);
		String last = "";
		while (m.find()) last = m.group(1);
		return cleanJavadoc(last);
	}

	static String cleanJavadoc(String raw) {
		if (raw == null) return "";
		StringBuilder sb = new StringBuilder();
		for (String line : raw.split("\n")) {
			String l = line.trim().replaceFirst("^\\*\\s?", "").trim();
			if (l.startsWith("@")) break;
			sb.append(l).append(' ');
		}
		return sb.toString().replaceAll("<[^>]+>", " ").replaceAll("\\{@\\w+\\s+([^}]*)}", "$1")
				.replaceAll("\\s+", " ").trim();
	}

	static String firstSentence(String s) {
		if (s == null || s.isBlank()) return "";
		Matcher m = Pattern.compile("^(.+?[.。])(\\s|$)").matcher(s.trim());
		return (m.find() ? m.group(1) : s.trim()).replaceAll("[.。]$", "");
	}

	/** 앞쪽 연속 어노테이션 텍스트 (@A @B(..) ...) */
	static String leadingAnnotations(String part) {
		String sk = skeleton(part);
		int i = 0, end = 0;
		while (true) {
			i = skipWs(sk, i);
			if (i < sk.length() && sk.charAt(i) == '@') {
				Matcher m = Pattern.compile("@[\\w.]+").matcher(sk);
				if (!m.find(i) || m.start() != i) break;
				int j = skipWs(sk, m.end());
				i = j < sk.length() && sk.charAt(j) == '(' ? matchParen(sk, j) + 1 : m.end();
				end = i;
			} else if (sk.startsWith("final ", i)) {
				i += 6;
				end = i;
			} else break;
		}
		return part.substring(0, end);
	}

	/** 어노테이션 텍스트 → {단순이름: 인자문자열} */
	static Map<String, String> annotations(String text) {
		Map<String, String> out = new LinkedHashMap<>();
		String sk = skeleton(text);
		Matcher m = Pattern.compile("@([\\w.]+)").matcher(sk);
		int from = 0;
		while (m.find(from)) {
			String name = m.group(1);
			name = name.substring(name.lastIndexOf('.') + 1);
			int j = skipWs(sk, m.end());
			String args = "";
			if (j < sk.length() && sk.charAt(j) == '(') {
				int close = matchParen(sk, j);
				args = text.substring(j + 1, close);
				from = close + 1;
			} else from = m.end();
			if (!name.equals("interface")) out.put(name, args);
		}
		return out;
	}

	static String lastAnnotationBlock(String head) {
		String sk = skeleton(head);
		int i = Math.max(sk.lastIndexOf(';'), sk.lastIndexOf('}'));
		return head.substring(i + 1);
	}

	/** 어노테이션 인자에서 key = 값(원문) — key 가 value 이고 단일 인자면 인자 전체 */
	static String rawAttr(String args, String key) {
		if (args == null || args.isBlank()) return "";
		for (String part : splitTop(args)) {
			Matcher m = Pattern.compile("^\\s*(\\w+)\\s*=\\s*(.*)$", Pattern.DOTALL).matcher(part);
			if (m.find()) {
				if (m.group(1).equals(key)) return m.group(2).trim();
			} else if (key.equals("value")) return part.trim();
		}
		return "";
	}

	/** 문자열 속성 (연결된 "a" + "b" 결합) */
	static String strAttr(String args, String key) {
		List<String> ss = strings(rawAttr(args, key));
		return String.join("", ss);
	}

	static String valueAttr(String args) {
		String v = rawAttr(args, "value");
		List<String> ss = strings(v);
		return ss.isEmpty() ? v : ss.get(0);
	}

	static String nameAttr(String args, String fallback) {
		for (String k : List.of("name", "value")) {
			String v = strAttr(args, k);
			if (!v.isEmpty()) return v;
		}
		return fallback;
	}

	static List<String> mappingPaths(String args) {
		if (args == null) return List.of();
		String v = rawAttr(args, "value");
		if (v.isEmpty()) v = rawAttr(args, "path");
		return strings(v);
	}

	static String requestMethod(String args) {
		Matcher m = Pattern.compile("RequestMethod\\.(\\w+)").matcher(args == null ? "" : args);
		return m.find() ? m.group(1) : "GET";
	}

	static String mediaType(String expr) {
		if (expr == null || expr.isEmpty()) return "";
		List<String> ss = strings(expr);
		if (!ss.isEmpty()) return ss.get(0);
		if (expr.contains("MULTIPART")) return "multipart/form-data";
		if (expr.contains("JSON")) return "application/json";
		if (expr.contains("FORM_URLENCODED")) return "application/x-www-form-urlencoded";
		return expr;
	}

	/** 문자열 리터럴 목록 (이스케이프 해제) */
	static List<String> strings(String s) {
		List<String> out = new ArrayList<>();
		if (s == null) return out;
		Matcher m = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(s);
		while (m.find()) out.add(m.group(1).replace("\\\"", "\"").replace("\\n", "\n").replace("\\\\", "\\"));
		return out;
	}

	static String joinPath(String base, String p) {
		String b = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
		if (p.isEmpty()) return b.isEmpty() ? "/" : b;
		return b + (p.startsWith("/") ? p : "/" + p);
	}

	static String join(String a, String b) {
		if (a == null || a.isEmpty()) return b == null ? "" : b;
		if (b == null || b.isEmpty()) return a;
		return a + " / " + b;
	}

	static String clip(String s) {
		return s.length() > CELL_MAX ? s.substring(0, CELL_MAX) + "\n...(생략)" : s;
	}

	static String upperSnake(String s) {
		return s.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toUpperCase();
	}

	static String fileBase(Path p) {
		return p.getFileName().toString().replace(".java", "");
	}

	static String uniqueSheetName(String name, Set<String> used) {
		String n = name.replaceAll("[\\[\\]:*?/\\\\]", "_");
		if (n.length() > 31) n = n.substring(0, 31);
		String base = n;
		for (int i = 2; used.contains(n); i++) {
			String suf = "(" + i + ")";
			n = (base.length() + suf.length() > 31 ? base.substring(0, 31 - suf.length()) : base) + suf;
		}
		used.add(n);
		return n;
	}

	/** 최상위 콤마 분리 (괄호/제네릭 인식, 문자열·주석 안의 콤마는 무시) */
	static List<String> splitTop(String s) {
		String sk = skeleton(s);
		List<String> out = new ArrayList<>();
		int d = 0, from = 0;
		for (int i = 0; i < sk.length(); i++) {
			char c = sk.charAt(i);
			if (c == '<' || c == '(' || c == '{' || c == '[') d++;
			else if (c == '>' || c == ')' || c == '}' || c == ']') d--;
			else if (c == ',' && d == 0) {
				out.add(s.substring(from, i));
				from = i + 1;
			}
		}
		if (from < s.length() && !s.substring(from).isBlank()) out.add(s.substring(from));
		return out;
	}

	static int skipWs(String s, int i) {
		while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
		return i;
	}

	static int matchParen(String s, int open) { return matchPair(s, open, '(', ')'); }

	static int matchBrace(String s, int open) { return matchPair(s, open, '{', '}'); }

	static int matchAngle(String s, int open) { return matchPair(s, open, '<', '>'); }

	static int matchPair(String s, int open, char o, char c) {
		int d = 0;
		for (int i = open; i < s.length(); i++) {
			char ch = s.charAt(i);
			if (ch == o) d++;
			else if (ch == c && --d == 0) return i;
		}
		return s.length() - 1;
	}

	// ======================================================================
	// xlsx 작성 (외부 라이브러리 없이 SpreadsheetML 직접 작성, inline string)
	// ======================================================================

	static final int S_DEFAULT = 0, S_HEAD = 1, S_BODY = 2, S_SECTION = 3, S_LABEL = 4, S_CODE = 5, S_TITLE = 6,
			S_CENTER = 7, S_LINK = 8;

	static final class XSheet {
		final String name;
		final int[] widths;
		final List<XRow> rows = new ArrayList<>();
		int freezeRow = 0;
		boolean autoFilter = false;

		XSheet(String name, int[] widths) {
			this.name = name;
			this.widths = widths;
		}

		XSheet add(XRow r) {
			rows.add(r);
			return this;
		}
	}

	static final class XRow {
		final String[] cells;
		final int[] styles;
		final List<String> merges = new ArrayList<>();
		final Map<Integer, String> links = new HashMap<>();
		double height = -1;

		XRow(String[] cells, int[] styles) {
			this.cells = cells;
			this.styles = styles;
		}

		static XRow of(int style, String... cells) {
			int[] st = new int[cells.length];
			Arrays.fill(st, style);
			return new XRow(cells, st);
		}

		XRow style(int col, int style) {
			styles[col] = style;
			return this;
		}

		XRow center(int... cols) {
			for (int c : cols) if (styles[c] == S_BODY) styles[c] = S_CENTER;
			return this;
		}

		/** "B:F,H:I" 형태 */
		XRow merge(String ranges) {
			merges.addAll(List.of(ranges.split(",")));
			return this;
		}

		XRow height(double h) {
			height = h;
			return this;
		}

		/** 다른 시트 행으로 내부 링크 (row: 0-based 행 index) */
		XRow link(int col, String sheet, int row) {
			links.put(col, "'" + sheet.replace("'", "''") + "'!A" + row);
			return this;
		}
	}

	static final String STYLES = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
			+ "<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
			+ "<fonts count=\"5\">"
			+ "<font><sz val=\"10\"/><name val=\"맑은 고딕\"/></font>"
			+ "<font><b/><sz val=\"10\"/><color rgb=\"FFFFFFFF\"/><name val=\"맑은 고딕\"/></font>"
			+ "<font><b/><sz val=\"10\"/><name val=\"맑은 고딕\"/></font>"
			+ "<font><sz val=\"9\"/><name val=\"Consolas\"/></font>"
			+ "<font><u/><sz val=\"10\"/><color rgb=\"FF0563C1\"/><name val=\"맑은 고딕\"/></font></fonts>"
			+ "<fills count=\"6\"><fill><patternFill patternType=\"none\"/></fill>"
			+ "<fill><patternFill patternType=\"gray125\"/></fill>"
			+ "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FF1F3864\"/><bgColor indexed=\"64\"/></patternFill></fill>"
			+ "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FFDDEBF7\"/><bgColor indexed=\"64\"/></patternFill></fill>"
			+ "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FFEDEDED\"/><bgColor indexed=\"64\"/></patternFill></fill>"
			+ "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FF4472C4\"/><bgColor indexed=\"64\"/></patternFill></fill></fills>"
			+ "<borders count=\"2\"><border><left/><right/><top/><bottom/><diagonal/></border>"
			+ "<border><left style=\"thin\"><color rgb=\"FFA6A6A6\"/></left><right style=\"thin\"><color rgb=\"FFA6A6A6\"/></right>"
			+ "<top style=\"thin\"><color rgb=\"FFA6A6A6\"/></top><bottom style=\"thin\"><color rgb=\"FFA6A6A6\"/></bottom><diagonal/></border></borders>"
			+ "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>"
			+ "<cellXfs count=\"9\">"
			// 0 기본
			+ "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/>"
			// 1 표 헤더 (흰 굵은 글씨 / 파랑)
			+ "<xf numFmtId=\"0\" fontId=\"1\" fillId=\"5\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyFill=\"1\" applyBorder=\"1\" applyAlignment=\"1\">"
			+ "<alignment horizontal=\"center\" vertical=\"center\" wrapText=\"1\"/></xf>"
			// 2 본문
			+ "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"1\" xfId=\"0\" applyBorder=\"1\" applyAlignment=\"1\">"
			+ "<alignment vertical=\"top\" wrapText=\"1\"/></xf>"
			// 3 섹션 (굵게 / 연파랑)
			+ "<xf numFmtId=\"0\" fontId=\"2\" fillId=\"3\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyFill=\"1\" applyBorder=\"1\" applyAlignment=\"1\">"
			+ "<alignment vertical=\"center\"/></xf>"
			// 4 라벨 (굵게 / 회색)
			+ "<xf numFmtId=\"0\" fontId=\"2\" fillId=\"4\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyFill=\"1\" applyBorder=\"1\" applyAlignment=\"1\">"
			+ "<alignment horizontal=\"center\" vertical=\"center\" wrapText=\"1\"/></xf>"
			// 5 코드 (Consolas)
			+ "<xf numFmtId=\"0\" fontId=\"3\" fillId=\"0\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyBorder=\"1\" applyAlignment=\"1\">"
			+ "<alignment vertical=\"top\" wrapText=\"1\"/></xf>"
			// 6 블록 제목 (흰 굵은 글씨 / 남색)
			+ "<xf numFmtId=\"0\" fontId=\"1\" fillId=\"2\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyFill=\"1\" applyBorder=\"1\" applyAlignment=\"1\">"
			+ "<alignment vertical=\"center\"/></xf>"
			// 7 본문 가운데
			+ "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"1\" xfId=\"0\" applyBorder=\"1\" applyAlignment=\"1\">"
			+ "<alignment horizontal=\"center\" vertical=\"top\" wrapText=\"1\"/></xf>"
			// 8 링크
			+ "<xf numFmtId=\"0\" fontId=\"4\" fillId=\"0\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyBorder=\"1\" applyAlignment=\"1\">"
			+ "<alignment vertical=\"top\" wrapText=\"1\"/></xf>"
			+ "</cellXfs>"
			+ "<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles>"
			+ "</styleSheet>";

	static void writeXlsx(Path out, List<XSheet> sheets) throws IOException {
		try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(out.toFile()), StandardCharsets.UTF_8)) {
			StringBuilder ct = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
					+ "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
					+ "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
					+ "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
					+ "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>"
					+ "<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>");
			for (int i = 0; i < sheets.size(); i++)
				ct.append("<Override PartName=\"/xl/worksheets/sheet").append(i + 1)
						.append(".xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>");
			ct.append("</Types>");
			put(zos, "[Content_Types].xml", ct.toString());

			put(zos, "_rels/.rels", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
					+ "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
					+ "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>"
					+ "</Relationships>");

			StringBuilder wb = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
					+ "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
					+ "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets>");
			for (int i = 0; i < sheets.size(); i++)
				wb.append("<sheet name=\"").append(xmlEsc(sheets.get(i).name)).append("\" sheetId=\"").append(i + 1)
						.append("\" r:id=\"rId").append(i + 1).append("\"/>");
			wb.append("</sheets>");
			// 자동 필터 정의 이름 (Excel 필수)
			StringBuilder dn = new StringBuilder();
			for (int i = 0; i < sheets.size(); i++) {
				XSheet s = sheets.get(i);
				if (!s.autoFilter || s.rows.isEmpty()) continue;
				dn.append("<definedName name=\"_xlnm._FilterDatabase\" localSheetId=\"").append(i).append("\" hidden=\"1\">'")
						.append(xmlEsc(s.name.replace("'", "''"))).append("'!$A$1:$").append(colLetter(s.widths.length - 1))
						.append("$").append(s.rows.size()).append("</definedName>");
			}
			if (dn.length() > 0) wb.append("<definedNames>").append(dn).append("</definedNames>");
			wb.append("</workbook>");
			put(zos, "xl/workbook.xml", wb.toString());

			StringBuilder wr = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
					+ "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">");
			for (int i = 0; i < sheets.size(); i++)
				wr.append("<Relationship Id=\"rId").append(i + 1)
						.append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet")
						.append(i + 1).append(".xml\"/>");
			wr.append("<Relationship Id=\"rId").append(sheets.size() + 1)
					.append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>");
			wr.append("</Relationships>");
			put(zos, "xl/_rels/workbook.xml.rels", wr.toString());

			put(zos, "xl/styles.xml", STYLES);
			for (int i = 0; i < sheets.size(); i++) put(zos, "xl/worksheets/sheet" + (i + 1) + ".xml", sheetXml(sheets.get(i)));
		}
	}

	static String sheetXml(XSheet s) {
		StringBuilder sb = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
				+ "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
				+ "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">"
				+ "<sheetViews><sheetView workbookViewId=\"0\" zoomScale=\"90\" zoomScaleNormal=\"90\">");
		if (s.freezeRow > 0)
			sb.append("<pane ySplit=\"").append(s.freezeRow).append("\" topLeftCell=\"A").append(s.freezeRow + 1)
					.append("\" activePane=\"bottomLeft\" state=\"frozen\"/>");
		sb.append("</sheetView></sheetViews><sheetFormatPr defaultRowHeight=\"15\"/><cols>");
		for (int i = 0; i < s.widths.length; i++)
			sb.append("<col min=\"").append(i + 1).append("\" max=\"").append(i + 1).append("\" width=\"")
					.append(s.widths[i]).append("\" customWidth=\"1\"/>");
		sb.append("</cols><sheetData>");
		List<String> merges = new ArrayList<>();
		List<String> links = new ArrayList<>();
		for (int r = 0; r < s.rows.size(); r++) {
			XRow row = s.rows.get(r);
			int rn = r + 1;
			double h = row.height > 0 ? row.height : autoHeight(row, s.widths);
			sb.append("<row r=\"").append(rn).append("\"");
			if (h > 0) sb.append(" ht=\"").append(h).append("\" customHeight=\"1\"");
			sb.append(">");
			for (int i = 0; i < row.cells.length; i++)
				sb.append(cell(colLetter(i) + rn, row.styles[i], row.cells[i]));
			sb.append("</row>");
			for (String m : row.merges) {
				String[] bc = m.split(":");
				merges.add(bc[0] + rn + ":" + bc[1] + rn);
			}
			for (var en : row.links.entrySet())
				links.add("<hyperlink ref=\"" + colLetter(en.getKey()) + rn + "\" location=\"" + xmlEsc(en.getValue())
						+ "\" display=\"" + xmlEsc(row.cells[en.getKey()]) + "\"/>");
		}
		sb.append("</sheetData>");
		if (s.autoFilter && !s.rows.isEmpty())
			sb.append("<autoFilter ref=\"A1:").append(colLetter(s.widths.length - 1)).append(s.rows.size()).append("\"/>");
		if (!merges.isEmpty()) {
			sb.append("<mergeCells count=\"").append(merges.size()).append("\">");
			for (String m : merges) sb.append("<mergeCell ref=\"").append(m).append("\"/>");
			sb.append("</mergeCells>");
		}
		if (!links.isEmpty()) sb.append("<hyperlinks>").append(String.join("", links)).append("</hyperlinks>");
		sb.append("<pageMargins left=\"0.5\" right=\"0.5\" top=\"0.5\" bottom=\"0.5\" header=\"0.3\" footer=\"0.3\"/>");
		sb.append("</worksheet>");
		return sb.toString();
	}

	/** 줄 수 기반 행 높이 추정 (병합 셀은 병합 폭 기준). 한 줄이면 기본 높이 */
	static double autoHeight(XRow row, int[] widths) {
		int[] span = new int[row.cells.length];
		Arrays.fill(span, 1);
		boolean[] covered = new boolean[row.cells.length];
		for (String m : row.merges) {
			String[] bc = m.split(":");
			int a = colIndex(bc[0]), b = colIndex(bc[1]);
			int w = 0;
			for (int i = a; i <= b && i < widths.length; i++) w += widths[i];
			span[a] = w;
			for (int i = a + 1; i <= b && i < covered.length; i++) covered[i] = true;
		}
		int maxLines = 1;
		for (int i = 0; i < row.cells.length; i++) {
			if (covered[i] || row.cells[i] == null || row.cells[i].isEmpty()) continue;
			int w = span[i] > 1 ? span[i] : (i < widths.length ? widths[i] : 10);
			int lines = 0;
			for (String l : row.cells[i].split("\n", -1)) {
				int len = 0;
				for (char c : l.toCharArray()) len += c > 0x2E80 ? 2 : 1; // 한글 등 전각 2칸
				lines += Math.max(1, (int) Math.ceil(len / Math.max(1.0, w * 1.1)));
			}
			maxLines = Math.max(maxLines, lines);
		}
		return maxLines <= 1 ? -1 : Math.min(409, maxLines * 13.5 + 3);
	}

	static String cell(String ref, int style, String text) {
		if (text == null || text.isEmpty()) return "<c r=\"" + ref + "\" s=\"" + style + "\"/>";
		return "<c r=\"" + ref + "\" s=\"" + style + "\" t=\"inlineStr\"><is><t xml:space=\"preserve\">"
				+ xmlEsc(clip(text)) + "</t></is></c>";
	}

	static String colLetter(int i) {
		String s = "";
		i++;
		while (i > 0) {
			int m = (i - 1) % 26;
			s = (char) ('A' + m) + s;
			i = (i - 1) / 26;
		}
		return s;
	}

	static int colIndex(String letters) {
		int n = 0;
		for (char c : letters.toCharArray()) n = n * 26 + (c - 'A' + 1);
		return n - 1;
	}

	static String xmlEsc(String s) {
		StringBuilder sb = new StringBuilder(s.length());
		for (char c : s.toCharArray()) {
			switch (c) {
			case '&' -> sb.append("&amp;");
			case '<' -> sb.append("&lt;");
			case '>' -> sb.append("&gt;");
			case '"' -> sb.append("&quot;");
			default -> {
				if (c < 0x20 && c != '\n' && c != '\t' && c != '\r') continue; // XML 불가 문자 제거
				sb.append(c);
			}
			}
		}
		return sb.toString();
	}

	static void put(ZipOutputStream zos, String name, String content) throws IOException {
		zos.putNextEntry(new ZipEntry(name));
		zos.write(content.getBytes(StandardCharsets.UTF_8));
		zos.closeEntry();
	}
}
