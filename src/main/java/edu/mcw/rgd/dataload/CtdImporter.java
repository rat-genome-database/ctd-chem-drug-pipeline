package edu.mcw.rgd.dataload;

import edu.mcw.rgd.dao.spring.StringMapQuery;
import edu.mcw.rgd.datamodel.*;
import edu.mcw.rgd.datamodel.ontology.Annotation;
import edu.mcw.rgd.datamodel.ontologyx.Term;
import edu.mcw.rgd.process.CounterPool;
import edu.mcw.rgd.process.MemoryMonitor;
import edu.mcw.rgd.process.Utils;
import org.apache.commons.collections4.MultiValuedMap;
import org.apache.commons.collections4.multimap.ArrayListValuedHashMap;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.BufferedWriter;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * @author mtutaj
 * @since 3/21/12
 * Run entire import machinery.
 * <p>
 * Gene-chemical interactions file CTD_chem_gene_ixns.tsv must have the following format (valid as of June 2012):
 * <pre>
 * Fields:
 * [0] ChemicalName
 * [1] ChemicalID (MeSH identifier)
 * [2] CasRN (CAS Registry Number)
 * [3] GeneSymbol
 * [4] GeneID (NCBI Gene identifier)
 * [5] GeneForms ('|'-delimited list) New!
 * [6] Organism (scientific name)
 * [7] OrganismID (NCBI Taxonomy identifier)
 * [8] Interaction
 * [9] InteractionActions ('|'-delimited list)
 * [10]PubmedIDs ('|'-delimited list)
 * </pre>
 */
public class CtdImporter {

    private final Logger logStatus = LogManager.getLogger("status");
    private final Logger logDeletedAnnots = LogManager.getLogger("deletedAnnots");
    private final Logger logInsertedAnnots = LogManager.getLogger("insertedAnnots");
    private final Logger logUpdatedAnnots = LogManager.getLogger("updatedAnnots");
    private final Logger logMultiMatch = LogManager.getLogger("multiMatch");
    private final Logger logNoMatch = LogManager.getLogger("noMatch");
    private final Logger logUpdatedAnnotNotes = LogManager.getLogger("updatedAnnotNotes");

    private String aspect;
    private int obsoleteAnnotLimit;
    private int owner;
    private String dataSource;
    private int refRgdId;

    final private CtdDAO dao = new CtdDAO();
    private CtdParser parser;
    private int maxXrefSourceLength;

    private Date startTimeStamp; // timestamp when the pipeline was started

    // CHEBI terms keyed by CasRN -- note: there could be multiple terms for one CasRN
    final private MultiValuedMap<String,Term> mapCasRNToChebiTerm = new ArrayListValuedHashMap<>();

    // map of MESH ids to CHEBI terms
    final private MultiValuedMap<String,Term> mapMeshToChebi = new ArrayListValuedHashMap<>();

    final private ConcurrentHashMap<String, List<Annotation>> incomingAnnots = new ConcurrentHashMap<>();
    final private ConcurrentHashMap<String, List<Annotation>> inRgdAnnots = new ConcurrentHashMap<>();
    private String version;

    final private CounterPool counters = new CounterPool();

    /**
     * run entire import
     * <ol>
     *     <li>load chemical gene interaction types from CTD_chem_gene_ixn_types.tsv file</li>
     *     <li>load chemical gene interactions from CTD_chem_gene_ixns.tsv file</li>
     *     <li>load chemicals from CTD_chemicals.tsv.gz file</li>
     *     <li>match every chemical by CasRN against CHEBI ontology</li>
     * </ol>
     * @throws Exception exception
     */
    public void run() throws Exception {

        logStatus.info(""); // blank line separating runs in the status log
        logStatus.info(getVersion());

        MemoryMonitor memoryMonitor = new MemoryMonitor();
        memoryMonitor.start();

        startTimeStamp = new Date();

        logStatus.info("   " + dao.getConnectionInfo());

        SimpleDateFormat sdt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        logStatus.info("   started at " + sdt.format(startTimeStamp));

        parser.init();

        dumpTotalNotesLength("AT_BEGIN");

        loadCasRNsMappedToChebiAccIds();

        loadMeshMappedToChebiAccIds();

        // download file with gene - chemical interactions
        parser.downloadChemicals(mapCasRNToChebiTerm, mapMeshToChebi, dao, counters);

        // parse all chemicals
        List<CtdRecord> ctdRecords = parser.process(counters);

        // map of NCBI gene ids to Gene objects for speedup
        // in Gene notes we keep the match type, f.e. INTERACTIONS_MATCH_BY_SYMBOL
        final Map<String, Gene> mapGenes = Collections.synchronizedMap(new HashMap<>());

        ctdRecords.parallelStream().forEach(rec -> {

            try {
                rec.initQC();

                // load gene by NCBI GENE ID
                synchronized (mapGenes) {
                    // match chemical by NCBI GeneId with a gene
                    rec.gene = null;

                    // consult gene cache first
                    if (mapGenes.containsKey(rec.interaction.getGeneID())) {
                        rec.gene = mapGenes.get(rec.interaction.getGeneID());
                    } else {

                        List<Gene> genes = dao.getActiveGenesByXdbId(XdbId.XDB_KEY_NCBI_GENE, rec.interaction.getGeneID());
                        if (genes.size() == 1) {
                            Gene gene = genes.get(0);
                            gene.setNotes("INTERACTIONS_MATCH  BY_NCBI_GENEID");
                            mapGenes.put(rec.interaction.getGeneID(), gene);
                            rec.gene = gene;
                        }
                    }
                }

                if (rec.gene != null) {
                    if (rec.gene.getSpeciesTypeKey() == rec.interaction.getSpeciesTypeKey()) {
                        counters.increment(rec.gene.getNotes());
                    }
                    else {
                        String matchInfo = rec.gene.getNotes();
                        // interaction species is different from gene-from-GeneId species!
                        // find the ortholog
                        rec.gene = dao.getOrtholog(rec.gene.getRgdId(), rec.interaction.getSpeciesTypeKey(), rec.interaction.getGeneSymbol());
                        if( rec.gene!=null ) {
                            counters.increment(matchInfo+"  VIA ORTHOLOGY");
                        }
                    }
                }

                // load gene by symbol/alias if not a match by NCBI gene id
                if (rec.gene == null) {
                    // no match by NCBI geneid -- try to match by gene symbol
                    List<Gene> genes = dao.getAllGenesBySymbol(rec.interaction.getGeneSymbol(), rec.interaction.getSpeciesTypeKey());
                    if (genes.isEmpty()) {
                        counters.increment("INTERACTIONS_MATCH  NONE");
                        logNoMatch.debug("GENEID=" + rec.interaction.getGeneID() + " SYMBOL=" + rec.interaction.getGeneSymbol() + " species=" + rec.interaction.getSpeciesTypeKey());
                    }
                    else
                    if (genes.size() > 1) {
                        // multiple genes in RGD -- try to match by symbol
                        String msg = "GENEID=" + rec.interaction.getGeneID() + " SYMBOL=" + rec.interaction.getGeneSymbol() + " species=" + rec.interaction.getSpeciesTypeKey();
                        for (Gene gene : genes) {
                            msg += "\n   RGDID=" + gene.getRgdId() + " SYMBOL=" + gene.getSymbol();
                        }

                        for (Gene gene : genes) {
                            if (Utils.stringsAreEqualIgnoreCase(gene.getSymbol(), rec.interaction.getGeneSymbol())) {
                                rec.gene = gene;
                                gene.setNotes("INTERACTIONS_MATCH  MULTI -- PICKED ONE BY GENE SYMBOL");
                                break;
                            }
                        }
                        if (rec.gene == null) {
                            counters.increment("INTERACTIONS_MATCH  MULTI -- SKIPPED");
                        } else {
                            msg += "\n   MULTIMATCH BY NCBI GENEID; SINGLE MATCH BY GENE SYMBOL";
                            counters.increment(rec.gene.getNotes());
                        }
                        logMultiMatch.debug(msg);
                    } else if (genes.size() == 1) {
                        rec.gene = genes.get(0);
                        counters.increment(rec.gene.getNotes());
                    }
                }

                // load ortholog genes (only for rat/mouse/human)
                if (rec.gene != null) {
                    if( rec.gene.getSpeciesTypeKey()==SpeciesType.RAT
                     || rec.gene.getSpeciesTypeKey()==SpeciesType.MOUSE
                     || rec.gene.getSpeciesTypeKey()==SpeciesType.HUMAN)
                    {
                        rec.homologs = new ArrayList<>(dao.getRatMouseHumanHomologs(rec.gene.getRgdId()));
                    } else {
                        rec.homologs = new ArrayList<>(1);
                    }
                    rec.homologs.add(rec.gene);// add selfie to homologs
                }

                // annotations
                createIncomingAnnotations(rec);
                qcAnnots(rec);

            } catch (Exception e) {
                Utils.printStackTrace(e, logStatus);
                throw new RuntimeException(e);
            }
        });

        loadAnnots(counters);

        deleteObsoleteAnnotations(counters);

        dumpTotalNotesLength("AT_FINISH");

        logStatus.info(counters.dumpAlphabetically());

        memoryMonitor.stop();
        logStatus.info(memoryMonitor.getSummary());

        logStatus.info("=== OK === elapsed time: " + Utils.formatElapsedTime(startTimeStamp.getTime(), System.currentTimeMillis()));
    }


    void createIncomingAnnotations(CtdRecord rec) throws Exception {

        // compute qualifiers
        String qualifier;
        if( rec.interaction.getInteractionActions().indexOf('|')>0 ) {
            qualifier = "multiple interactions";
        }
        else {
            qualifier = rec.interaction.getInteractionActions().replace('^',' ');
        }

        // for every matching CasRN, create incoming annotations
        Collection<Term> terms = rec.chemical.getCasRN()==null ? null : mapCasRNToChebiTerm.get(rec.chemical.getCasRN());
        if( terms==null || terms.isEmpty() ) {
            terms = mapMeshToChebi.get(rec.chemical.getChemicalID());
        }
        if( (terms==null || terms.isEmpty()) && rec.chemical.chebiTerms!=null ) {
            terms = rec.chemical.chebiTerms;
        }

        if( terms!=null ) {
            for (Term term : terms) {

                if (!dao.ensureChebiTermHasMeshSynonym(term.getAccId(), rec.chemical.getChemicalID())) {
                    counters.increment("XREF_MESH_SYNONYMS_ADDED");
                }

                if (rec.homologs != null) {
                    for (Gene gene : rec.homologs) {
                        createAnnotations(rec, gene, term, qualifier);
                    }
                }
            }
        }
    }

    void createAnnotations(CtdRecord rec, Gene gene, Term term, String qualifier) {

        Gene sourceGene = rec.gene;
        String evidence = sourceGene.getRgdId()==gene.getRgdId() ? "EXP" : "ISO";
        String notes = rec.interaction.getInteraction();
        String xrefSource = rec.interaction.getPubmedIds();

        Annotation annot = new Annotation();
        annot.setAnnotatedObjectRgdId(gene.getRgdId());
        annot.setAspect(getAspect());
        annot.setCreatedBy(getOwner());
        annot.setLastModifiedBy(getOwner());
        annot.setDataSrc(getDataSource());
        annot.setEvidence(evidence);
        annot.setCreatedDate(new Date());
        annot.setLastModifiedDate(annot.getCreatedDate());
        annot.setObjectName(gene.getName());
        annot.setObjectSymbol(gene.getSymbol());
        annot.setRgdObjectKey(RgdId.OBJECT_KEY_GENES);
        annot.setRefRgdId(getRefRgdId());
        annot.setTerm(term.getTerm());
        annot.setTermAcc(term.getAccId());
        annot.setXrefSource(xrefSource);
        annot.setQualifier(qualifier);
        annot.setNotes(notes);
        annot.setSpeciesTypeKey(gene.getSpeciesTypeKey());

        // sourceGene is the gene from which the annotation originally came from;
        // desired piece of info in ortholog annotations
        if( sourceGene.getRgdId()!=gene.getRgdId() ) {
            annot.setWithInfo("RGD:"+sourceGene.getRgdId());
        }

        // add this annotation to incoming annotations
        rec.incomingAnnots.add(annot);
    }

    void qcAnnots(CtdRecord rec) throws Exception {

        // are there any annotations to be processed?
        if( rec.incomingAnnots.isEmpty() )
            return;

        // process all incoming annotations
        for( int i=0; i<rec.incomingAnnots.size(); i++ ) {

            Annotation incomingAnnot = rec.incomingAnnots.get(i);
            String annotKey = computeAnnotKey(incomingAnnot);
            List<Annotation> annots = incomingAnnots.computeIfAbsent(annotKey,
                    k -> Collections.synchronizedList(new ArrayList<>()));
            annots.add(incomingAnnot);

            inRgdAnnots.computeIfAbsent(annotKey,
                    k -> {
                        try {
                            return dao.getAnnotationsByAnnot(incomingAnnot);
                        } catch(Exception e) {
                            throw new RuntimeException(e);
                        }
                    });
        }
    }

    /**
     * unique key of an annotation, except XREF_SOURCE and NOTES; null and empty values are treated alike
     */
    static String computeAnnotKey(Annotation annot) {
        return annot.getTermAcc() + "~"
                + annot.getAnnotatedObjectRgdId() + "~"
                + (annot.getRefRgdId()!=null ? annot.getRefRgdId() : 0) + "~"
                + annot.getEvidence() + "~"
                + Utils.defaultString(annot.getWithInfo()) + "~"
                + Utils.defaultString(annot.getQualifier()) + "~"
                + Utils.defaultString(annot.getQualifier2()) + "~"
                + Utils.defaultString(annot.getAssociatedWith());
    }

    void loadAnnots(CounterPool counters) throws Exception {
        long time0 = System.currentTimeMillis();

        dumpTotalNotesLength("BEFORE_UPDATE_NOTES_XREFSRC");

        logStatus.debug("INCOMING ANNOTS BUCKETS:"+incomingAnnots.size());
        //AtomicInteger i=new AtomicInteger(0);
        AtomicInteger annotCount=new AtomicInteger(0);

        incomingAnnots.entrySet().parallelStream().forEach( entry -> {
            List<Annotation> annots = entry.getValue();
            annotCount.addAndGet(annots.size());
            //logStatus.debug((i.incrementAndGet()) + ". " + annotCount);
            try {
                process(counters, annots, entry.getKey());
            } catch(Exception e) {
                Utils.printStackTrace(e, logStatus);
                throw new RuntimeException(e);
            }
        });

        logStatus.debug("INCOMING ANNOTS DONE: "+annotCount);

        logStatus.info("LOAD ANNOTS OK -- elapsed "+Utils.formatElapsedTime(time0, System.currentTimeMillis()));
    }

    void process(CounterPool counters, List<Annotation> incomingAnnots, String annotKey) throws Exception {

        // double check
        if( incomingAnnots.isEmpty() ) {
            return;
        }

        List<Annotation> mergedIncomingAnnots = mergeAnnots(incomingAnnots, getMaxXrefSourceLength());

        List<Annotation> annotsInRgd = inRgdAnnots.get(annotKey);

        for( Annotation annot: mergedIncomingAnnots ) {
            // load annots in RGD
            if (annotsInRgd.isEmpty()) {
                dao.insertAnnotation(annot);
                logInsertedAnnots.debug("inserted RGD:" + annot.getAnnotatedObjectRgdId() + " " + annot.getTermAcc() + " " + annot.getXrefSource() + " " + annot.getNotes()
                        +" "+SpeciesType.getCommonName(annot.getSpeciesTypeKey())+" "+annot.getEvidence());

                // annotation has been inserted
                counters.increment("ANNOTATIONS_" + annot.getEvidence() + "_INSERTED");
                counters.increment("ANNOTATIONS_" + SpeciesType.getCommonName(annot.getSpeciesTypeKey()).toUpperCase() + "_INSERTED");
                continue;
            }

            logUpdatedAnnots.debug("RGD:" + annot.getAnnotatedObjectRgdId() + " " + annot.getTermAcc() + " " + annot.getXrefSource());
            counters.increment("ANNOTATIONS_" + annot.getEvidence() + "_MATCHED");
            counters.increment("ANNOTATIONS_" + SpeciesType.getCommonName(annot.getSpeciesTypeKey()).toUpperCase() + "_MATCHED");

            // find the annot in RGD with same xrefSource, if possible, for update
            int i;
            Annotation annotInRgd = null;
            for( i=0; i<annotsInRgd.size(); i++ ) {
                Annotation ann = annotsInRgd.get(i);
                if (Utils.stringsAreEqual(ann.getXrefSource(), annot.getXrefSource())) {
                    annotInRgd = ann;
                    break;
                }
            }
            if( annotInRgd!=null ) {
                annotsInRgd.remove(i);
            } else {
                annotInRgd = annotsInRgd.remove(0);
            }

            // check if annotation notes and/or xref_source has to be updated
            if (Utils.stringsAreEqualIgnoreCase(annot.getNotes(), annotInRgd.getNotes())
                    && Utils.stringsAreEqualIgnoreCase(annot.getXrefSource(), annotInRgd.getXrefSource())) {

                // the annotation is up-to-date
                dao.updateLastModified(annotInRgd.getKey());
                counters.increment("ANNOTATIONS_UPDATED_TIME");
            } else {
                // update notes and xref_source of the annotation

                logUpdatedAnnotNotes.debug("RGDID:" + annot.getAnnotatedObjectRgdId() + " " + annot.getTermAcc() + " " + annot.getXrefSource() + " NOTESLEN=" + annot.getNotes().length()
                        + "\n OLD:" + annotInRgd.getXrefSource() + " - " + annotInRgd.getNotes()
                        + "\n NEW:" + annot.getXrefSource() + " - " + annot.getNotes());

                dao.updateAnnotationNotesAndXRefSource(annotInRgd.getKey(), annot.getNotes(), annot.getXrefSource());
                counters.increment("ANNOTATIONS_UPDATED_TIME_NOTES_XREFSRC");
            }
        }
    }

    List<Annotation> mergeAnnots(List<Annotation> incomingAnnots, int maxXRefSourceLen) throws Exception {

        List<Annotation> results = new ArrayList<>();
        int pos = 0;
        int n = incomingAnnots.size();

        while( pos < n ) {

            Annotation merged = (Annotation) incomingAnnots.get(pos).clone();
            Set<String> noteSet = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            Set<String> pmidSet = new TreeSet<>();
            addNotesAndPmids(incomingAnnots.get(pos), noteSet, pmidSet);
            int xrefLen = joinedLength(pmidSet); // current length of '|'-joined pmidSet
            pos++;

            while( pos < n ) {
                // project cost of merging the next annotation without copying pmidSet or concatenating
                String xs = incomingAnnots.get(pos).getXrefSource();
                List<String> toAdd = new ArrayList<>();
                int projectedLen = xrefLen;
                boolean overflow = false;
                if( xs != null && !xs.isEmpty() ) {
                    for( String p : xs.split("\\|") ) {
                        if( pmidSet.contains(p) || toAdd.contains(p) ) {
                            continue;
                        }
                        int sep = projectedLen > 0 ? 1 : 0;
                        if( projectedLen + sep + p.length() > maxXRefSourceLen ) {
                            overflow = true;
                            break;
                        }
                        projectedLen += sep + p.length();
                        toAdd.add(p);
                    }
                }
                if( overflow ) {
                    break; // current merged annotation is complete
                }
                pmidSet.addAll(toAdd);
                xrefLen = projectedLen;
                addNotes(incomingAnnots.get(pos), noteSet);
                pos++;
            }

            merged.setNotes(Utils.concatenate(noteSet, "; "));
            String xref = Utils.concatenate(pmidSet, "|");
            if( xref.length() <= maxXRefSourceLen ) {
                merged.setXrefSource(xref);
                results.add(merged);
            } else {
                // single annotation's own pmids exceed limit; split into fitting chunks
                StringBuilder sb = new StringBuilder();
                for( String pmid : pmidSet ) {
                    if( sb.length() > 0 && sb.length() + 1 + pmid.length() > maxXRefSourceLen ) {
                        Annotation chunk = (Annotation) merged.clone();
                        chunk.setXrefSource(sb.toString());
                        results.add(chunk);
                        sb.setLength(0);
                    }
                    if( sb.length() > 0 ) sb.append("|");
                    sb.append(pmid);
                }
                merged.setXrefSource(sb.toString());
                results.add(merged);
            }
        }

        if( incomingAnnots.size() > 1 && results.size() < incomingAnnots.size() ) {
            Annotation first = incomingAnnots.get(0);
            logStatus.debug("  merged " + incomingAnnots.size() + "->" + results.size()
                    + " RGD:" + first.getAnnotatedObjectRgdId()
                    + " " + first.getTermAcc() + " " + first.getTerm());
        }
        return results;
    }

    private int joinedLength(Set<String> pmidSet) {
        if( pmidSet.isEmpty() ) return 0;
        int len = pmidSet.size() - 1; // separators
        for( String p : pmidSet ) len += p.length();
        return len;
    }

    void addNotesAndPmids(Annotation ann, Set<String> noteSet, Set<String> pmidSet) {
        addNotes(ann, noteSet);
        addPmids(ann, pmidSet);
    }

    void addNotes(Annotation ann, Set<String> noteSet) {
        String notes = ann.getNotes();
        if( notes != null && !notes.isEmpty() ) {
            Collections.addAll(noteSet, notes.split("; "));
        }
    }

    void addPmids(Annotation ann, Set<String> pmidSet) {
        String xrefSrc = ann.getXrefSource();
        if( xrefSrc != null && !xrefSrc.isEmpty() ) {
            Collections.addAll(pmidSet, xrefSrc.split("\\|"));
        }
    }

    void deleteObsoleteAnnotations(CounterPool counters) throws Exception {

        List<Annotation> obsoleteAnnotations = dao.getAnnotationsModifiedBeforeTimestamp(getOwner(), startTimeStamp);
        if( obsoleteAnnotations.size() > getObsoleteAnnotLimit() ) {

            String msg = "*******************************\n" +
                "There are more obsolete annotations ("+obsoleteAnnotations.size()+
                " than the built-in delete limit of "+getObsoleteAnnotLimit()+
                "; DELETE ABORTED!\n" +
                "******************************\n";
            logStatus.warn(msg);
            counters.add("OBSOLETE_ANNOTATIONS", obsoleteAnnotations.size());
            return;
        }

        for( Annotation obsoleteAnnot: obsoleteAnnotations ) {
            logDeletedAnnots.debug("DELETE " + obsoleteAnnot.dump("|"));
            counters.increment("ANNOTATIONS_"+obsoleteAnnot.getEvidence() + "_DELETED");
        }

        dao.deleteAnnotations(obsoleteAnnotations);
    }

    void loadCasRNsMappedToChebiAccIds() throws Exception {

        for( StringMapQuery.MapPair pair: dao.getChebiSynonymsWithCasRN() ) {

            // synonym value is the cas_nr followed by source, f.e. "CAS:5142-23-4 "ChemIDplus"
            // this must be made to "5142-23-4"
            String casDecorated = pair.stringValue;
            int spacePos = casDecorated.indexOf(" ");
            String cas = spacePos>0 ? casDecorated.substring(4, spacePos) : casDecorated.substring(4).trim();

            Term term = dao.getTermByAccId(pair.keyValue);
            Collection<Term> terms = mapCasRNToChebiTerm.get(cas);
            if( terms!=null ) {
                for( Term t: terms ) {
                    if( t.getAccId().equals(term.getAccId()) ) {
                        term = null;
                        break;
                    }
                }
            }
            if( term!=null ) {
                mapCasRNToChebiTerm.put(cas, term);
            }
        }

        counters.add("CHEBI_TERMS_WITH_CASRN", mapCasRNToChebiTerm.size());

        // dump casrn-to-chebi into a file
        dumpMultiMap("data/casrn_to_chebi.txt", mapCasRNToChebiTerm);
    }

    void loadMeshMappedToChebiAccIds() throws Exception {

        for( StringMapQuery.MapPair pair: dao.getChebiSynonymsWithMesh() ) {

            mapMeshToChebi.put(pair.stringValue, dao.getTermByAccId(pair.keyValue));
        }

        counters.add("CHEBI_TERMS_WITH_MESH", mapMeshToChebi.size());

        // dump mesh-to-chebi into a file
        dumpMultiMap("data/mesh_to_chebi.txt", mapMeshToChebi);
    }

    void dumpMultiMap(String fname, MultiValuedMap<String,Term> multimap) throws IOException {
        // dump the multimap into a tab-delimited file
        BufferedWriter out = new BufferedWriter(new FileWriter(fname));
        for( String key: new TreeSet<>(multimap.keySet()) ) {
            Collection<Term> terms = multimap.get(key);
            for( Term term: terms ) {
                out.write(key+"\t"+term.getAccId()+"\t"+term.getTerm()+"\n");
            }
        }
        out.close();
    }

    void dumpTotalNotesLength(String statName) throws Exception {
        long totalLength = dao.getTotalNotesLengthForChebiAnnotations();
        counters.add("TOTAL_NOTES_LENGTH_"+statName, (int)totalLength);

        totalLength = dao.getTotalXRefSourceLengthForChebiAnnotations();
        counters.add("TOTAL_XREF_SOURCE_LENGTH_"+statName, (int)totalLength);
    }

    public void setAspect(String aspect) {
        this.aspect = aspect;
    }

    public String getAspect() {
        return aspect;
    }

    public void setOwner(int owner) {
        this.owner = owner;
    }

    public int getOwner() {
        return owner;
    }

    public void setDataSource(String dataSource) {
        this.dataSource = dataSource;
    }

    public String getDataSource() {
        return dataSource;
    }

    public void setRefRgdId(int refRgdId) {
        this.refRgdId = refRgdId;
    }

    public int getRefRgdId() {
        return refRgdId;
    }

    public void setObsoleteAnnotLimit(int obsoleteAnnotLimit) {
        this.obsoleteAnnotLimit = obsoleteAnnotLimit;
    }

    public int getObsoleteAnnotLimit() {
        return obsoleteAnnotLimit;
    }

    public void setParser(CtdParser parser) {
        this.parser = parser;
    }

    public void setMaxXrefSourceLength(int maxXrefSourceLength) {
        this.maxXrefSourceLength = maxXrefSourceLength;
    }

    public int getMaxXrefSourceLength() {
        return maxXrefSourceLength;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public String getVersion() {
        return version;
    }
}
