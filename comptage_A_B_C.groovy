/*
 * Comptage A / B / C et ratios par région, avec export directement lisible dans Excel.
 *
 *  - A    : cellules classées par un CLASSIFIEUR D'OBJETS (ex. SOX2+)
 *  - B, C : régions créées par deux CLASSIFIEURS DE PIXELS différents ;
 *           on compte les cellules dont le centre tombe dans ces régions,
 *           ainsi que le nombre et l'aire des régions
 *  - DAPI : toutes les cellules détectées (StarDist ou Cell detection)
 *
 * Avant de lancer :
 *  - les cellules doivent déjà être détectées sur chaque image ;
 *  - les classifieurs (objets et pixels) doivent être enregistrés dans le projet ;
 *  - les régions où compter (ex. organoïdes) doivent être annotées. S'il n'y en a pas,
 *    l'image entière est utilisée.
 *
 * Lancement : Automate > Run for project (without save).
 * Pour vérifier visuellement sur une seule image : ouvrir l'image et cliquer sur Run.
 *
 * Résultats, dans le dossier du projet :
 *  - resultats/comptage_ABC/par_image/<image>.csv : un fichier par image
 *  - resultats/comptage_ABC/tableau_ABC.csv : toutes les images, s'ouvre dans Excel
 */

import org.locationtech.jts.geom.Coordinate
import org.locationtech.jts.geom.prep.PreparedGeometryFactory
import qupath.lib.objects.PathCellObject
import qupath.lib.roi.GeometryTools

// ============================ PARAMÈTRES ============================

// Classifieur d'objets à appliquer, ou null s'il est déjà appliqué
def classifieurObjets = "SOX2_KI67"
// Classe comptée comme A (une cellule "SOX2: KI67" compte pour SOX2 et pour KI67)
def classeA = "SOX2"
// Nom de A dans le tableau
def nomA = "A"

// Classifieurs de pixels : une ligne par région
//   nom         : nom dans le tableau, et classe donnée aux régions créées
//                 (choisir un nom qui n'est pas déjà utilisé pour tes propres annotations)
//   classifieur : nom du classifieur de pixels enregistré dans le projet
//   classe      : classe de sortie du classifieur à garder (null = toutes les classes non ignorées)
//   aireMin     : aire minimale d'une région, en µm²
//   aireTrouMin : les trous plus petits que cette aire sont bouchés, en µm²
def regions = [
    [nom: "B", classifieur: "classifieur_B", classe: null, aireMin: 50, aireTrouMin: 50],
    [nom: "C", classifieur: "classifieur_C", classe: null, aireMin: 50, aireTrouMin: 50],
]

// Ratios à calculer, en % : [numérateur, dénominateur]
// Noms utilisables : DAPI, A, B, C, A_dans_B, A_dans_C, B_et_C, A_dans_B_et_C
// (remplacer A, B, C par les noms choisis plus haut)
def ratios = [
    ["A", "DAPI"],
    ["B", "DAPI"],
    ["C", "DAPI"],
    ["A", "B"],
    ["A_dans_B", "B"],
    ["A_dans_C", "C"],
]

// Classe des annotations où compter (ex. "Organoide"), ou null pour toutes les annotations
// de premier niveau
def classeParent = null

// ====================================================================

def server = getCurrentServer()
def cal = server.getPixelCalibration()
def um2ParPixel = cal.getPixelWidthMicrons() * cal.getPixelHeightMicrons()
def nomImage = getProjectEntry()?.getImageName() ?: server.getMetadata().getName()
def nomsRegions = regions.collect { it.nom } as Set
def classeDe = { obj -> obj.getPathClass()?.toString() }

// 0) Supprimer les régions B/C d'un lancement précédent (les cellules sont gardées)
def anciennes = getAnnotationObjects().findAll { nomsRegions.contains(classeDe(it)) }
if (anciennes) removeObjects(anciennes, true)

// 1) Régions parentes (ex. organoïdes)
def parents = getAnnotationObjects().findAll {
    it.getParent() != null && it.getParent().isRootObject() &&
    (classeParent == null || classeDe(it) == classeParent)
}
if (parents.isEmpty()) {
    print "Aucune annotation parente trouvée : l'image entière est utilisée"
    createFullImageAnnotation(true)
    parents = getSelectedObjects().toList()
}
def ensembleParents = parents as Set
def trouverParent = { obj ->
    def p = obj.getParent()
    while (p != null && !ensembleParents.contains(p)) p = p.getParent()
    return p
}

// 2) Classifieur d'objets -> A
if (classifieurObjets) runObjectClassifier(classifieurObjets)

// 3) Classifieurs de pixels -> régions B et C
def zones = [:]                    // nom de la région -> géométrie préparée (union des objets)
def statsRegions = [:]             // parent -> nom -> [n, aire en µm²]
parents.each { p -> statsRegions[p] = regions.collectEntries { r -> [r.nom, [n: 0, aire: 0d]] } }

regions.each { r ->
    def avant = getAnnotationObjects() as Set
    selectObjects(parents)
    createAnnotationsFromPixelClassifier(r.classifieur, r.aireMin, r.aireTrouMin, "SPLIT")
    def nouvelles = getAnnotationObjects().findAll { !avant.contains(it) }

    // Ne garder que la classe demandée, puis renommer avec le nom choisi (B, C...)
    def aJeter = r.classe == null ? [] : nouvelles.findAll { classeDe(it) != r.classe }
    if (aJeter) removeObjects(aJeter, true)
    def ensembleAJeter = aJeter as Set
    nouvelles = nouvelles.findAll { !ensembleAJeter.contains(it) }
    def classeR = getPathClass(r.nom)
    nouvelles.each { it.setPathClass(classeR) }

    nouvelles.each { a ->
        def p = trouverParent(a)
        if (p != null) {
            statsRegions[p][r.nom].n++
            statsRegions[p][r.nom].aire += a.getROI().getArea() * um2ParPixel
        }
    }

    def geoms = nouvelles.collect { it.getROI().getGeometry() }
    if (geoms) {
        def union
        try {
            union = GeometryTools.union(geoms)
        } catch (Exception e) {
            union = GeometryTools.union(geoms.collect { it.buffer(0) })
        }
        zones[r.nom] = PreparedGeometryFactory.prepare(union)
    }
    print "${r.nom} : ${nouvelles.size()} région(s) créée(s) par ${r.classifieur}"
}
fireHierarchyUpdate()

// 4) Comptage des cellules
def cles = ["DAPI", nomA]
regions.each { r -> cles += [r.nom, "${nomA}_dans_${r.nom}".toString()] }
def nomTous = regions.collect { it.nom }.join("_et_")
if (regions.size() > 1) cles += [nomTous, "${nomA}_dans_${nomTous}".toString()]

def comptes = [:]
parents.each { p -> comptes[p] = cles.collectEntries { [it, 0] } }

def fabrique = GeometryTools.getDefaultFactory()
def cellules = getDetectionObjects().findAll { !it.isTile() }
cellules.each { c ->
    def p = trouverParent(c)
    if (p == null) return
    def m = comptes[p]
    def roi = (c instanceof PathCellObject && c.getNucleusROI() != null) ? c.getNucleusROI() : c.getROI()
    def point = fabrique.createPoint(new Coordinate(roi.getCentroidX(), roi.getCentroidY()))
    def classes = classeDe(c) ? classeDe(c).split(":").collect { it.trim() } : []
    def estA = classes.contains(classeA)

    m["DAPI"]++
    if (estA) m[nomA]++
    def dansTous = true
    regions.each { r ->
        def dedans = zones[r.nom] != null && zones[r.nom].contains(point)
        if (dedans) {
            m[r.nom]++
            if (estA) m["${nomA}_dans_${r.nom}".toString()]++
        } else {
            dansTous = false
        }
    }
    if (regions.size() > 1 && dansTous) {
        m[nomTous]++
        if (estA) m["${nomA}_dans_${nomTous}".toString()]++
    }
}

// 5) Écriture du tableau
def fmt = { double v -> Double.isNaN(v) ? "" : String.format(Locale.FRANCE, "%.2f", v) }
def entete = ["Image", "Region", "Aire_region_mm2"] + cles
regions.each { r -> entete += ["Nb_regions_${r.nom}".toString(), "Aire_${r.nom}_mm2".toString()] }
ratios.each { entete << "%${it[0]}/${it[1]}".toString() }

def lignes = [entete.join(";")]
parents.eachWithIndex { p, i ->
    def m = comptes[p]
    def nomRegion = p.getName() ?: classeDe(p) ?: "Region_${i + 1}"
    def valeurs = [nomImage, nomRegion, fmt(p.getROI().getArea() * um2ParPixel / 1e6)]
    cles.each { valeurs << m[it].toString() }
    regions.each { r ->
        def s = statsRegions[p][r.nom]
        valeurs += [s.n.toString(), fmt(s.aire / 1e6)]
    }
    ratios.each { ratio ->
        def num = m[ratio[0]]
        def den = m[ratio[1]]
        if (num == null || den == null) {
            print "Attention : ratio ${ratio[0]}/${ratio[1]} inconnu (vérifie les noms)"
            valeurs << ""
        } else {
            valeurs << fmt(den == 0 ? Double.NaN : 100d * num / den)
        }
    }
    lignes << valeurs.join(";")
}

def dossier = buildFilePath(PROJECT_BASE_DIR, "resultats", "comptage_ABC")
def dossierImages = new File(buildFilePath(dossier, "par_image"))
dossierImages.mkdirs()
def nomFichier = nomImage.replaceAll('[\\\\/:*?"<>|]', '_') + ".csv"
new File(dossierImages, nomFichier).setText(lignes.join("\n") + "\n", "UTF-8")

// Tableau complet : rassemble les fichiers de toutes les images déjà traitées
def fichiers = dossierImages.listFiles().findAll { it.name.endsWith(".csv") }.sort { it.name }
def tout = [entete.join(";")]
fichiers.each { f -> tout += f.readLines("UTF-8").drop(1).findAll { it.trim() } }
def contenu = "\uFEFF" + tout.join("\r\n") + "\r\n"   // \uFEFF : pour qu'Excel lise bien les accents
def sortie = new File(dossier, "tableau_ABC.csv")
try {
    sortie.setText(contenu, "UTF-8")
} catch (Exception e) {
    def horodatage = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date())
    sortie = new File(dossier, "tableau_ABC_${horodatage}.csv")
    sortie.setText(contenu, "UTF-8")
    print "tableau_ABC.csv est ouvert dans Excel : copie écrite dans ${sortie.name}"
}
print "${nomImage} : ${parents.size()} région(s), ${cellules.size()} cellule(s) -> ${sortie}"
