// Fiji Groovy | Draw named regions or review Find Maxima on maximum-intensity projections.
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import ij.IJ
import ij.ImagePlus
import ij.CompositeImage
import ij.ImageStack
import ij.WindowManager
import ij.gui.*
import ij.io.RoiDecoder
import ij.io.RoiEncoder
import ij.plugin.ZProjector
import ij.plugin.filter.MaximumFinder
import ij.plugin.filter.RankFilters
import ij.process.LUT
import java.awt.Color
import java.awt.FlowLayout
import java.awt.Point
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.swing.*

if (SwingUtilities.isEventDispatchThread()) {
    Thread.start { mainWorkflow() }
} else mainWorkflow()
return

void mainWorkflow() {
    int oldTool = Toolbar.getToolId()
    try {
        workflow()
    } catch (Exception e) {
        IJ.log('ROI / Find Maxima: ' + e.toString())
        IJ.showMessage('操作中止', e.message ?: e.toString())
        e.printStackTrace()
    } finally {
        if (oldTool >= 0 && Toolbar.getInstance() != null) IJ.setTool(oldTool)
    }
}

File folderPrompt(String title) {
    String path = new ij.io.DirectoryChooser(title).directory
    path ? new File(path) : null
}

// Drawing sessions are keyed by the original filename, never by a row number.
File progressFile(File dir) { new File(dir,'Drawing_Progress.json') }

File freshDrawingFolder(File root) {
    String stem='Drawn_ROIs_'+new java.text.SimpleDateFormat('yyyyMMdd_HHmmss').format(new Date())
    File f=new File(root,stem)
    int seq=1
    while (f.exists()) f=new File(root,stem+'_'+(++seq))
    f
}

Map drawingProgress(File folder, Map cfg, String nextName) {
    def channels=cfg.display.collect { c,limits ->
        [channel:c,low:limits[0],high:limits[1],rgb:cfg.colors[c].RGB]
    }
    def data=[version:1,names:cfg.names,nextImage:nextName,channels:channels,
              tool:cfg.clickTrace ? 2 : (cfg.tool==Toolbar.POLYGON ? 1 : 0)]
    atomicWrite(progressFile(folder)) { tmp -> tmp.setText(JsonOutput.toJson(data),'UTF-8') }
    data
}

int firstMissing(List files, Map zips, int start=0) {
    int k=Math.max(0,start)
    while (k<files.size() && zips.containsKey(files[k].name)) k++
    k
}

Map inspectBatch(File dir,Map sources) {
    File marker=progressFile(dir)
    Map meta=marker.isFile() ? (Map)new JsonSlurper().parseText(marker.getText('UTF-8')) : [:]
    if (marker.isFile() && (meta.version!=1 || !meta.names)) throw new IOException('进度文件无法识别。')
    Map saved=[:]
    List names=meta.names
    def all=dir.listFiles()
    if (all==null) throw new IOException('无法读取目录。')
    for (File zip in all) {
        if (!zip.isFile() || !zip.name.endsWith('_ROIs.zip')) continue
        String name=zip.name.substring(0,zip.name.length()-9)
        if (!sources.containsKey(name)) throw new IOException('找不到原图 '+name)
        def keys=readRegions(zip,null).keySet().toList()
        if (!names) names=keys
        if (keys!=names) throw new IOException('区域名称或顺序不一致 '+name)
        saved[name]=zip
    }
    if (!names) return null
    [dirs:[dir],live:marker.isFile(),meta:meta,zips:saved,names:names,
     stamp:marker.isFile() ? marker.lastModified() : dir.lastModified()]
}

List drawingChoices(File root,List files) {
    Map lookup=files.collectEntries { [(it.name):it] }
    List existing=[],legacy=[],notices=[]
    def dirs=root.listFiles()
    if (dirs==null) throw new IOException('无法读取图片文件夹。')
    for (File dir in dirs) {
        if (!dir.isDirectory() || !dir.name.startsWith('Drawn_ROIs_')) continue
        try {
            Map option=inspectBatch(dir,lookup)
            if (option) (option.live ? existing : legacy).add(option)
        } catch (Exception e) {
            notices.add(dir.name+'  '+e.message)
        }
    }
    if (notices) onUI { JOptionPane.showMessageDialog(IJ.getInstance(),
        '以下目录无法安全续画，已保留原文件并排除这些目录。\n'+notices.join('\n')) }
    existing.sort { a,b -> b.stamp <=> a.stamp }
    legacy.sort { a,b -> b.stamp <=> a.stamp }
    // Only offer a union of disjoint batches having exactly the same ordered labels.
    def combined=[]
    legacy.groupBy { it.names }.values().each { group ->
        if (group.size()<2) return
        Map union=[:]
        group.each { union.putAll(it.zips) }
        if (union.size()==group.sum { it.zips.size() }) {
            combined.add([dirs:group.collect { it.dirs[0] },zips:union,names:group[0].names,meta:[:],live:false])
        } else {
            IJ.log('旧批次有同名图片，请选择单个批次继续，未自动合并。')
        }
    }
    List choices=existing+combined+legacy
    choices.each { o ->
        int cursor=files.findIndexOf { it.name==o.meta.nextImage }
        o.missing=firstMissing(files,o.zips)
        o.start=cursor>=0 ? cursor : o.missing
        o.label=(o.live ? '继续  '+o.dirs[0].name : (o.dirs.size()>1 ? '合并并继续  '+o.dirs.size()+' 个旧目录' : '导入  '+o.dirs[0].name))+
            '    ·    '+o.zips.size()+' / '+files.size()+'    '+o.names.take(5).join('、')
    }
    choices
}

Map selectDrawing(File root,List files) {
    List choices=drawingChoices(root,files)
    def fresh=[label:'新建独立批次（从第一张开始）',start:0,missing:0,meta:[:],zips:[:],dirs:[],live:false]
    if (!choices) return fresh
    choices.add(fresh)
    return onUI {
        def batches=new JComboBox(choices.collect { it.label } as String[])
        def start=new JComboBox(files.withIndex().collect { file,i -> (i+1)+' / '+files.size()+'    '+file.name } as String[])
        def message=new JLabel()
        def details=new JTextArea(3,42)
        details.editable=false
        def missing=new JButton('定位第一张未保存')
        def update={
            Map o=choices[batches.selectedIndex]
            details.text=o.dirs.collect { it.name }.join('\n')
            details.caretPosition=0
            message.text=o.is(fresh) ? '新建结果目录，保留所有旧批次。' :
                (o.missing==files.size() ? '全部已保存。需要复查时可手动选图。' :
                (o.live ? '接着上次的位置画，继续保存到原结果目录。' : '复制旧 ROI 到一个新目录，原目录保持不变。'))
            start.selectedIndex=o.start<files.size() ? o.start : -1
            start.enabled=!o.is(fresh)
            missing.enabled=!o.is(fresh) && o.missing<files.size()
        }
        batches.addActionListener { update() }
        missing.addActionListener { start.selectedIndex=choices[batches.selectedIndex].missing }
        update()
        def content=['选择画区批次',batches,new JScrollPane(details),message,'起始图片（可直接指定）',start,missing] as Object[]
        while (true) {
            if (JOptionPane.showConfirmDialog(IJ.getInstance(),content,'继续划区域',
                JOptionPane.OK_CANCEL_OPTION,JOptionPane.PLAIN_MESSAGE)!=JOptionPane.OK_OPTION) return null
            if (start.selectedIndex<0) return null
            Map o=choices[batches.selectedIndex]
            o.start=start.selectedIndex
            return o
        }
    }
}

// The script writes quoted CSV, with commas and embedded quotes escaped.
List drawingCells(String line) {
    line=line.replaceFirst(/^\uFEFF/,'')
    def matcher=(line =~ /(?:^|,)"((?:""|[^"])*)"/)
    List cells=[]
    int end=0
    while (matcher.find()) {
        if (matcher.start()!=end) return []
        cells.add(matcher.group(1).replace('""','"'))
        end=matcher.end()
    }
    end==line.length() ? cells : []
}

Map existingAreas(List dirs,List names) {
    Map rows=[:]
    for (File dir in dirs) {
        File csv=new File(dir,'ROI_Areas.csv')
        if (!csv.isFile()) continue
        def lines=csv.readLines('UTF-8')
        if (!lines || drawingCells(lines[0])!=areaHeaders(names)) continue
        lines.drop(1).each { line ->
            List cells=drawingCells(line)
            if (cells.size()==3+2*names.size()) rows[cells[1]]=cells
        }
    }
    rows
}

Map restoreDrawing(List items,Map chosen,File folder,Map cfg) {
    Map rows=new TreeMap()
    Map cache=existingAreas(chosen.dirs,cfg.names)
    items.eachWithIndex { item,int index ->
        File source=item.file
        File old=chosen.zips[source.name]
        if (!old) return
        File dest=new File(folder,old.name)
        if (!chosen.live) Files.copy(old.toPath(),dest.toPath())
        def rois=readRegions(dest,null)
        if (rois.keySet().toList()!=cfg.names) throw new IOException('区域名称与进度不一致 '+old.name)
        List row=cache[source.name]
        int n=cfg.names.size()
        def sizes=rois.values().collect { roi ->
            def mask=roi.mask
            mask ? countMask((byte[])mask.pixels) : roi.bounds.width*roi.bounds.height
        }
        // Load the full original only if an area record is missing or inconsistent.
        if (row && row.takeRight(n)==sizes.collect { it.toString() } &&
                row[0]==source.canonicalPath && row[2]==old.canonicalPath &&
                row.drop(3).take(n).every { !it || it.isBigDecimal() }) {
            rows[index]=[source.canonicalPath,source.name,dest.canonicalPath]+
                row.drop(3).take(n).collect { it ? it.toDouble() : null }+sizes
        } else {
            def original=openMicroscopy(source)
            try { rows[index]=areaRow(source,dest,readRegions(dest,original),original.calibration) }
            finally { original.close() }
        }
    }
    rows
}

void initializeDrawing(List items,Map chosen,File folder,Map cfg) {
    if (!chosen.live && !folder.mkdir()) throw new IOException('无法新建目录 '+folder)
    cfg.startIndex=chosen.start
    cfg.history=restoreDrawing(items,chosen,folder,cfg)
    if (cfg.history) {
        def csv=new File(folder,'ROI_Areas.csv')
        if (chosen.live && csv.isFile() && !new File(folder,'ROI_Areas.before_resume.bak').exists())
            Files.copy(csv.toPath(),new File(folder,'ROI_Areas.before_resume.bak').toPath())
        csvTable(csv,[areaHeaders(cfg.names)]+cfg.history.values().toList())
    }
    drawingProgress(folder,cfg,items[chosen.start].file.name)
}


void workflow() {
    int mode = onUI {
        JOptionPane.showOptionDialog(IJ.getInstance(), '请选择本次操作', 'Fiji  ·  图像分析 V7',
            JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null,
            ['划区域','计数与矫正','荧光强度','取消'] as Object[], '划区域')
    }
    if (mode==2) { intensity7();return }
    if (!(mode in [0,1])) return
    boolean drawing = mode == 0
    File imageFolder = folderPrompt('选择原始图片文件夹')
    if (!imageFolder) return
    def files = (imageFolder.listFiles() ?: []).findAll {
        it.isFile() && it.name ==~ /(?i).+\.(tiff?|nd2|png|jpe?g)/
    }.sort { it.name.toLowerCase(Locale.ROOT).replaceAll(/\d+/) { String n -> n.padLeft(16, '0') } }
    if (!files) throw new IOException('图像目录没有 TIFF、ND2、PNG 或 JPEG 文件。')
    File roiFolder = drawing ? null : folderPrompt('选择区域 ROI 文件夹（含 .zip 或 .roi）')
    if (!drawing && !roiFolder) return
    def items = drawing ? files.collect { [file:it] } : matchFiles(files, roiFolder)
    if (!items) return
    Map chosen=drawing ? selectDrawing(imageFolder,files) : null
    if (drawing && !chosen) return
    File outputFolder = drawing ? (chosen.live ? chosen.dirs[0] : freshDrawingFolder(imageFolder)) :
        folderPrompt('选择复核 ROI 和计数结果的输出文件夹')
    if (!outputFolder) return
    def probe = openMicroscopy(items[drawing ? chosen.start : 0].file)
    int channels = probe.nChannels
    int depth = probe.bitDepth
    probe.close()
    def config = askSettings(channels, drawing, depth,chosen)
    if (config == null) return
    if (drawing && !askRegions(config)) return
    String sheet = drawing ? 'Fiji_ROI_Areas' : 'Fiji_FindMax'
    File scratch = Files.createTempDirectory('FijiExcel_').toFile()
    File bridge = new File(scratch, 'excel.ps1')
    File payload = new File(scratch, 'payload.json')
    try {
        bridge.setText(excelCode(), 'UTF-8')
        String workbook = null
        try {
            workbook = excel(bridge, payload, [action:'probe']).workbook
        } catch (IOException e) {
            if (!IJ.showMessageWithCancel('未连接 Excel',
                e.message + '\n确定后仅保存 ROI 和 CSV。若需实时写入，请取消并打开桌面版 Excel 后再运行。')) return
        }
        if (workbook && !IJ.showMessageWithCancel('确认 Excel 写入目标', workbook + '\n工作表  ' + sheet +
            '\n完成后请在 Excel 中保存工作簿。')) return
        Closure writeExcel = workbook ? { List rows ->
            excel(bridge, payload, [action:'write',workbook:workbook,rows:rows,
                areas:drawing,headers:drawing ? areaHeaders(config.names) : null])
        } : null
        if (drawing) initializeDrawing(items,chosen,outputFolder,config)
        IJ.log('输出目录  ' + outputFolder.absolutePath)
        if (drawing) runDrawing(items, config, outputFolder, writeExcel)
        else runReview(items, config, outputFolder, writeExcel)
        IJ.showMessage('本次操作结束', '输出目录\n' + outputFolder.absolutePath +
            (workbook ? '\n请在 Excel 中保存工作簿。' : '\n可在 Excel 中打开 CSV。'))
    } finally {
        Files.deleteIfExists(payload.toPath())
        Files.deleteIfExists(bridge.toPath())
        Files.deleteIfExists(scratch.toPath())
    }
}

def onUI(Closure task) {
    if (SwingUtilities.isEventDispatchThread()) return task()
    def job = new java.util.concurrent.FutureTask(task as java.util.concurrent.Callable)
    SwingUtilities.invokeAndWait(job)
    job.get()
}

List matchFiles(List<File> files, File folder) {
    def rois = (folder.listFiles() ?: []).findAll { it.isFile() && it.name ==~ /(?i).+\.(roi|zip)/ }
    def matches = files.collect { file ->
        String stem = file.name.replaceFirst(/\.[^.]+$/, '')
        def choices = rois.findAll { candidate ->
            String key = candidate.name.replaceFirst(/\.[^.]+$/, '')
            [stem, file.name, stem + '_ROIs', file.name + '_ROIs'].any { key.equalsIgnoreCase(it) }
        }
        [file:file, roi:choices.size() == 1 ? choices[0] : null, issue:choices.isEmpty() ? '缺少 ROI' : '多个匹配 ROI']
    }
    def ambiguous = matches.findAll { !it.roi && it.issue=='多个匹配 ROI' }
    if (ambiguous) throw new IOException('多个匹配 ROI，请检查\n'+ambiguous.take(10).collect { it.file.name }.join('\n'))
    def missing = matches.findAll { !it.roi }
    if (missing) {
        String msg = '缺少 ROI 的图片共 '+missing.size()+' 张。\n'+missing.take(10).collect { it.file.name }.join('\n')
        if (missing.size()==matches.size()) throw new IOException(msg)
        if (!IJ.showMessageWithCancel('仅处理有 ROI 的图片？',msg+'\n确定跳过缺少 ROI 的图片，取消退出。')) return []
        missing.each { IJ.log('跳过，缺少 ROI  '+it.file.name) }
        matches = matches.findAll { it.roi }
    }
    if (matches.collect { it.roi.canonicalPath }.toSet().size() != matches.size()) {
        throw new IOException('多张图像匹配到同一个 ROI。请检查重名的图像。')
    }
    return matches
}

ImagePlus openMicroscopy(File file) {
    ImagePlus imp
    if (file.name.toLowerCase(Locale.ROOT).endsWith('.nd2')) {
        try {
            def bf = Class.forName('loci.plugins.BF', true, IJ.classLoader)
            def options = Class.forName('loci.plugins.in.ImporterOptions', true, IJ.classLoader).newInstance()
            options.setId(file.absolutePath)
            options.setQuiet(true)
            options.setOpenAllSeries(true)
            def series = bf.openImagePlus(options)
            if (series.length != 1) {
                series.each { it.close() }
                throw new IOException('需要单序列 ND2：' + file.name)
            }
            imp = series[0]
        } catch (ClassNotFoundException e) {
            throw new IOException('打开 ND2 需要 Fiji 自带或已安装的 Bio-Formats。', e)
        }
    } else {
        imp = IJ.openImage(file.absolutePath)
    }
    if (imp == null) throw new IOException('无法读取图像：' + file.absolutePath)
    if (imp.nFrames != 1 || imp.bitDepth == 24) {
        imp.close()
        throw new IOException('请使用单时间点的原始灰度通道图像：' + file.name + '。RGB 合成图需先拆分通道。')
    }
    imp.deleteRoi()
    imp.setOverlay((Overlay) null)
    return imp
}

Map askSettings(int channels, boolean drawing, int depth,Map chosen=null) {
    return onUI {
        def labels = (1..channels).collect { 'C' + it } as String[]
        def palette = ['蓝':Color.BLUE, '绿':Color.GREEN, '红':Color.RED, '品红':Color.MAGENTA,
                       '青':Color.CYAN,'黄':Color.YELLOW,'橙':new Color(255,128,0),'灰白':Color.WHITE]
        def panel = new JPanel()
        panel.layout = new BoxLayout(panel,BoxLayout.Y_AXIS)
        def row = { Object... fields ->
            def line = new JPanel(new FlowLayout(FlowLayout.LEFT))
            fields.each { line.add(it instanceof String ? new JLabel(it) : it) }
            panel.add(line)
        }
        def target = new JComboBox(labels)
        target.selectedIndex = Math.min(2,channels-1)
        def median = new JTextField('2',4), prom = new JTextField('200',6)
        def edge = new JCheckBox('排除边缘峰',false)
        if (!drawing) {
            row('计数通道',target,'   Despeckle 次数',median,'   Prominence',prom,edge)
        }
        row('最大亮度投影   ·   勾选一个通道单独显示，勾选多个通道自动 Merge。')
        def grid = new JPanel(new java.awt.GridLayout(0,4,10,6))
        ['显示通道','伪彩','亮度下限','亮度上限'].each { grid.add(new JLabel(it)) }
        def controls = (1..channels).collect { c ->
            def show = new JCheckBox('C'+c, c==1 || c==Math.min(3,channels))
            def color = new JComboBox(palette.keySet() as String[])
            color.selectedIndex = (c - 1) % 7
            def low = new JTextField('0',7), high = new JTextField(depth == 8 ? '255' : '2000',7)
            if (chosen?.meta?.channels) {
                def prev=chosen.meta.channels.find { it.channel==c }
                show.selected=(prev!=null)
                if (prev) {
                    low.text=prev.low.toString()
                    high.text=prev.high.toString()
                    def entry=palette.find { k,v -> v.getRGB()==prev.rgb }
                    if (entry) color.selectedItem=entry.key
                }
            }
            [show,color,low,high].each { grid.add(it) }
            [show:show,color:color,low:low,high:high]
        }
        def scroll = new JScrollPane(grid)
        scroll.preferredSize = new java.awt.Dimension(490, Math.min(330,(int)grid.preferredSize.height+9))
        panel.add(scroll)
        def amount = new JTextField('5',5)
        if (drawing && chosen?.names) {
            amount.text=chosen.names.size().toString()
            amount.editable=false
            row('沿用已保存的区域数',amount,'   下一步确认绘制工具')
        } else if (drawing) row('每张图片需划区域数',amount,'   下一步设置名称和工具')
        else row('显示设置只影响预览。检测使用计数通道的原始投影强度。')
        while (true) {
            if (JOptionPane.showConfirmDialog(IJ.getInstance(),panel,drawing ? '划区域 · 显示设置' : '计数 · 检测与显示',
                    JOptionPane.OK_CANCEL_OPTION,JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return null
            try {
                int passes = Integer.parseInt(median.text.trim())
                double prominence = Double.parseDouble(prom.text.trim())
                int count = Integer.parseInt(amount.text.trim())
                Map display = [:], colors = [:]
                controls.eachWithIndex { ctrl, i ->
                    if (ctrl.show.selected) {
                        double low = Double.parseDouble(ctrl.low.text.trim())
                        double high = Double.parseDouble(ctrl.high.text.trim())
                        if (!Double.isFinite(low) || !Double.isFinite(high) || high <= low)
                            throw new IllegalArgumentException('C'+(i+1)+' 的亮度上限必须大于下限。')
                        display[i+1] = [low,high]
                        colors[i+1] = palette[ctrl.color.selectedItem]
                    }
                }
                if (!display || display.size()>7) throw new IllegalArgumentException('请选择 1 至 7 个显示通道。')
                if (passes<0 || prominence<0 || !Double.isFinite(prominence))
                    throw new IllegalArgumentException('去噪次数和 Prominence 不能为负数。')
                if (count<1 || count>1000) throw new IllegalArgumentException('区域数请填写 1 至 1000 的整数。')
                return [detection:drawing ? 0 : target.selectedIndex+1,display:display,colors:colors,
                        passes:passes,prominence:prominence,exclude:edge.selected,amount:count,
                        savedNames:chosen?.names,savedTool:chosen?.meta?.tool]
            } catch (NumberFormatException ignored) {
                JOptionPane.showMessageDialog(panel,'请检查数字格式。区域数和去噪次数须为整数。')
            } catch (IllegalArgumentException e) {
                JOptionPane.showMessageDialog(panel,e.message)
            }
        }
    }
}

boolean askRegions(Map config) {
    return onUI {
        def defaults = ['CA1','CA3ab','CA3c','hilus','DG']
        def grid = new JPanel(new java.awt.GridLayout(0,2,6,5))
        def fields = (1..config.amount).collect { n ->
            def field = new JTextField(n<=5 ? defaults[n-1] : 'ROI_'+n,15)
            if (config.savedNames) {
                field.text=config.savedNames[n-1]
                field.editable=false
            }
            grid.add(new JLabel('区域 '+n))
            grid.add(field)
            field
        }
        def scroll = new JScrollPane(grid)
        scroll.preferredSize = new java.awt.Dimension(390, Math.min(350,(int)grid.preferredSize.height+10))
        def tools = new JComboBox(['Freehand  ·  按住左键描边','Polygon  ·  逐点单击，双击闭合','Freehand（单击式） ·  单击开始，再次单击闭合'] as String[])
        if (config.savedTool in [0,1,2]) tools.selectedIndex=config.savedTool
        while (true) {
            int choice = JOptionPane.showConfirmDialog(IJ.getInstance(),
                ['按下列顺序逐区绘制，所有图片使用相同名称。',scroll,'绘制工具',tools] as Object[],
                '区域名称与工具',JOptionPane.OK_CANCEL_OPTION,JOptionPane.PLAIN_MESSAGE)
            if (choice != JOptionPane.OK_OPTION) return false
            def names = fields.collect { it.text.trim() }
            if (names.any { !it || it=='全图' || it.size()>100 || it==~/.*[\\\/:*?"<>|\p{Cntrl}].*/ ||
                    it==~/^[=+\-@].*/ || it.endsWith('.') } ||
                    names.collect { it.toLowerCase(Locale.ROOT) }.toSet().size()!=names.size()) {
                JOptionPane.showMessageDialog(IJ.getInstance(),'名称须唯一，限 1–100 字。请勿使用“全图”、特殊文件符号或公式前缀。')
                continue
            }
            config.names = names
            config.clickTrace = tools.selectedIndex == 2
            config.tool = tools.selectedIndex == 1 ? Toolbar.POLYGON : Toolbar.FREEROI
            return true
        }
    }
}

Map prepareImage(File file, Map config) {
    def source = openMicroscopy(file)
    ImagePlus projected
    try {
        int cMax = ([config.detection] + config.display.keySet()).max()
        if (source.nChannels < cMax) {
            throw new IOException(file.name + ' 只有 ' + source.nChannels + ' 个通道，需要 C' + cMax + '。')
        }
        projected = source.nSlices > 1 ? ZProjector.run(source, 'max') : source
        if (projected == null || projected.nChannels != source.nChannels || projected.nSlices != 1)
            throw new IOException('Z 最大投影未保留原始通道：' + file.name)
        List<Point> baseline = []
        if (config.detection) {
            def processor = projected.stack.getProcessor(config.detection as int).duplicate()
            processor.resetRoi()
            processor.resetThreshold()
            processor.setCalibrationTable(null)
            def median = new RankFilters()
            config.passes.times { median.rank(processor, 1d, RankFilters.MEDIAN) }
            def maxima = new MaximumFinder().getMaxima(processor, config.prominence as double, false, config.exclude as boolean)
            if (maxima == null) throw new IOException('Find Maxima 未返回结果：' + file.name)
            baseline = (0..<maxima.npoints).collect { new Point(maxima.xpoints[it], maxima.ypoints[it]) }
        }
        def stack = new ImageStack(projected.width, projected.height)
        def colors = [Color.BLUE, Color.GREEN, Color.RED, Color.MAGENTA, Color.CYAN, Color.YELLOW, Color.WHITE]
        config.display.keySet().each { c ->
            stack.addSlice('C' + c, projected.stack.getProcessor(c as int).duplicate())
        }
        def display = new ImagePlus(file.name, stack)
        display.setCalibration(projected.calibration.copy())
        if (config.display.size() == 1) {
            def range = config.display.values().first()
            int channel = config.display.keySet().first()
            Color chosen = config.colors?.get(channel) ?: colors[(channel-1)%colors.size()]
            display.setLut(LUT.createLutFromColor(chosen))
            display.setDisplayRange(range[0] as double, range[1] as double)
        } else {
            display.setDimensions(config.display.size(), 1, 1)
            display = new CompositeImage(display, CompositeImage.COMPOSITE)
            config.display.entrySet().eachWithIndex { entry, int i ->
                display.setChannelLut(LUT.createLutFromColor(config.colors?.get(entry.key) ?: colors[(entry.key - 1) % colors.size()]), i + 1)
                display.setPosition(i + 1, 1, 1)
                display.setDisplayRange(entry.value[0] as double, entry.value[1] as double)
            }
            display.setActiveChannels('1' * config.display.size())
        }
        return [display:display, baseline:baseline]
    } finally {
        if (projected != null && !projected.is(source)) projected.close()
        source.close()
    }
}

Map readRegions(File file, ImagePlus imp) {
    Map parts = [:]
    if (file.name.toLowerCase(Locale.ROOT).endsWith('.roi')) {
        parts[file.name] = file.bytes
    } else {
        new ZipFile(file).withCloseable { zip ->
            zip.entries().findAll { !it.directory && it.name.toLowerCase(Locale.ROOT).endsWith('.roi') }.each { entry ->
                String leaf = entry.name.tokenize('/').last()
                if (parts.containsKey(leaf)) throw new IOException('ROI 重名：' + file.name + ' / ' + leaf)
                parts[leaf] = zip.getInputStream(entry).withCloseable { it.bytes }
            }
        }
    }
    Map outlines = [:]
    parts.each { name, bytes ->
        Roi roi = new RoiDecoder(bytes, name).getRoi()
        if (!roi?.isArea()) return
        String label = roi.name ?: name.replaceFirst(/(?i)\.roi$/, '')
        def b = roi.bounds
        if (b.x < 0 || b.y < 0 || b.width<=0 || b.height<=0 ||
            (imp!=null && (b.x + b.width > imp.width || b.y + b.height > imp.height)) ||
            outlines.containsKey(label) || label == '全图') {
            throw new IOException('区域 ROI 越界、重名或使用保留名称：' + file.name + ' / ' + label)
        }
        roi.setPosition(0)
        roi.setName(label)
        outlines[label] = roi
    }
    if (!outlines) throw new IOException('没有可用的区域 ROI：' + file.name)
    return outlines
}

// Each control panel remembers its own desktop coordinates in ImageJ preferences.
// Fiji persists these preferences on normal exit. Do not change the image position.
@groovy.transform.CompileStatic
class RoiPanelLocation extends java.awt.event.ComponentAdapter {
    private final String prefKey
    RoiPanelLocation(String mode) {
        prefKey = 'roiFindMax.panel.' + mode
    }
    static java.awt.Rectangle usable(java.awt.GraphicsConfiguration config) {
        java.awt.Rectangle box = new java.awt.Rectangle(config.getBounds())
        java.awt.Insets pads = java.awt.Toolkit.getDefaultToolkit().getScreenInsets(config)
        box.@x += pads.left
        box.@y += pads.top
        box.@width -= pads.left + pads.right
        box.@height -= pads.top + pads.bottom
        return box
    }
    private static int bounded(int val, int start, int available, int size) {
        return Math.max(start,Math.min(val,start+Math.max(0,available-size)))
    }
    void attach(JDialog dlg, java.awt.GraphicsConfiguration monitor) {
        java.awt.Rectangle area = usable(monitor)
        int w=dlg.getWidth(), h=dlg.getHeight()
        int x=area.@x+area.@width-w-16, y=area.@y+area.@height-h-16
        String saved=ij.Prefs.get(prefKey,'')
        String[] parts=saved.split(',')
        if (parts.length==2) {
            try {
                int sx=Integer.parseInt(parts[0]), sy=Integer.parseInt(parts[1])
                java.awt.Rectangle prev=new java.awt.Rectangle(sx,sy,w,h)
                long best=0L
                for (java.awt.GraphicsDevice dev : java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
                    java.awt.Rectangle box=usable(dev.getDefaultConfiguration())
                    java.awt.Rectangle overlap=box.intersection(prev)
                    if (overlap.isEmpty()) continue
                    long score=(long)overlap.@width*overlap.@height
                    if (score>best) { area=box; best=score }
                }
                x=sx
                y=sy
            } catch (NumberFormatException ignored) {
                // Keep the initial position if the preference is invalid.
            }
        }
        dlg.setLocation(bounded(x,area.@x,area.@width,w),bounded(y,area.@y,area.@height,h))
        dlg.addComponentListener(this)
    }
    void remember(JDialog dlg) {
        if (!dlg.isShowing()) return
        Point p=dlg.getLocation()
        ij.Prefs.set(prefKey,Integer.toString(p.@x)+','+Integer.toString(p.@y))
    }
    @Override void componentMoved(java.awt.event.ComponentEvent event) {
        remember((JDialog)event.getComponent())
    }
}

void fitPreview(ImageWindow window, ImageCanvas canvas, JDialog dialog, RoiPanelLocation location) {
    def monitor=window.graphicsConfiguration
    window.setBounds(RoiPanelLocation.usable(monitor))
    window.validate()
    canvas.fitToWindow()
    location.attach(dialog,monitor)
}

List areaHeaders(List names) {
    ['Image path','Image','ROI ZIP'] + names.collect { it+' (mm2)' } + names.collect { it+' (px2)' }
}

List areaRow(File source,File zip,Map regions,def cal) {
    def records = buildRows([image:source.canonicalPath],source.name,regions,[],[],cal).drop(1)
    [source.canonicalPath,source.name,zip.canonicalPath] + records.collect { it[9] } + records.collect { it[8] }
}

void runDrawing(List items, Map config, File folder, Closure writeExcel) {
    Map byImage = config.history ?: new TreeMap()
    Map drafts = [:]
    int index = config.startIndex ?: 0
    Set savedNow=[] as Set
    def checkpoint={ int next ->
        if (config.containsKey('startIndex')) drawingProgress(folder,config,next<items.size() ? items[next].file.name : null)
    }
    int returningTo=-1
    while (index>=0 && index<items.size()) {
        File source = items[index].file
        def imp = prepareImage(source,config).display
        try {
            File zip = new File(folder,source.name + '_ROIs.zip')
            Map state = drafts.remove(index)
            if (state==null) state=[regions:zip.isFile() ? readRegions(zip,imp) : [:],dirty:false]
            Map reply = drawRegions(imp,config,index,items.size(),state,drafts.size())
            if (reply.stop) break
            int currentIndex=index
            if (reply.draft!=null) drafts[currentIndex]=reply.draft
            index=reply.next
            if (index<currentIndex) returningTo=Math.max(returningTo,currentIndex)
            else if (returningTo<0 || currentIndex>=returningTo) {
                returningTo=-1
                while (index<items.size() && byImage.containsKey(index) && !drafts.containsKey(index)) index++
            }
            if (!reply.regions) {
                checkpoint(index)
                continue
            }
            Map entries = [:]
            reply.regions.each { label,region -> entries[label+'.roi'] = RoiEncoder.saveAsByteArray(region) }
            List areaValues
            atomicWrite(zip) { tmp ->
                writeZip(tmp,entries)
                def check = readRegions(tmp,imp)
                if (check.keySet().toList()!=config.names)
                    throw new IOException('ROI 回读名称或顺序有误，请检查 ' + source.name)
                areaValues=areaRow(source,zip,check,imp.calibration)
            }
            byImage[currentIndex]=areaValues
            List rows=[areaHeaders(config.names)] + byImage.values().toList()
            IJ.log('已保存  ' + zip.absolutePath)
            while (true) {
                try {
                    csvTable(new File(folder,'ROI_Areas.csv'), rows)
                    break
                } catch (IOException e) {
                    if (!IJ.showMessageWithCancel('ROI 已保存，面积表未写入',e.message+
                        '\n请先关闭 ROI_Areas.csv，确定后重试。取消将另存一个副本。')) {
                        csvTable(new File(folder,'ROI_Areas_'+System.currentTimeMillis()+'.csv'),rows)
                        break
                    }
                }
            }
            savedNow.add(currentIndex)
            checkpoint(index)
            while (writeExcel != null) {
                try {
                    writeExcel([areaValues])
                    break
                } catch (IOException e) {
                    if (!IJ.showMessageWithCancel('ROI 和 CSV 已保存',e.message+
                        '\n确定重试。取消后本批次仅保存本地 ROI 和 CSV。')) writeExcel = null
                }
            }
            if (reply.stopAfter) break
        } finally {
            imp.close()
        }
    }
    IJ.log('本次已保存区域 ROI  ' + savedNow.size() + ' 张，累计 ' + byImage.size() + ' / ' + items.size() + ' 张')
}

Roi detachedCopy(Roi original) {
    if (original==null) return null
    Roi copy=(Roi) original.clone()
    copy.setImage(null)
    copy.setPosition(0)
    return copy
}


Map drawRegions(ImagePlus imp, Map config, int index, int total, Map state, int otherDrafts) {
    def response = new LinkedBlockingQueue<Map>()
    def ui = [:]
    Map regions = new LinkedHashMap(state.regions)
    boolean dirty = state.dirty as boolean
    boolean clickTrace = config.clickTrace == true
    List names = config.names
    def tool = config.tool as int
    SwingUtilities.invokeAndWait {
        def canvas = new FluorCanvas(imp.width,imp.height,!clickTrace && tool==Toolbar.FREEROI)
        canvas.polygonMode=tool==Toolbar.POLYGON
        def painter=canvas.sourceRGB.createGraphics()
        try { painter.drawImage(imp.getImage(),0,0,null) } finally {painter.dispose()}
        def window = new JFrame(imp.title)
        window.defaultCloseOperation=WindowConstants.DO_NOTHING_ON_CLOSE
        window.background=Color.BLACK
        window.contentPane=canvas
        def dialog = new JDialog(window,'划区域  '+(index+1)+' / '+total+'    '+imp.title,false)
        dialog.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
        def panel = new JPanel()
        panel.layout = new BoxLayout(panel,BoxLayout.Y_AXIS)
        def bar = { Object... widgets ->
            def line = new JPanel(new FlowLayout(FlowLayout.LEFT))
            widgets.each { line.add(it) }
            panel.add(line)
        }
        def status = new JLabel()
        def accept = new JButton('记录当前区域')
        def save = new JButton('保存并下一张')
        def undo = new JButton('重画上一区')
        def reset = new JButton('重画当前区')
        def skip = new JButton('跳过')
        def exit = new JButton('退出')
        exit.toolTipText='记住当前图片位置。未保存的轮廓不会保留。'
        def saveEnd = new JButton('保存并退出')
        saveEnd.toolTipText='保存全部区域，下次从下一张未保存的图继续。'
        def visible = new JCheckBox('显示已画区域',true)
        def back = new JButton('上一张')
        back.enabled=index>0
        def select = new JComboBox()
        def change = new JButton('重画所选区')
        String instructions=clickTrace ? '单击开始，移动描边，再单击闭合。右键取消描边。' :
            (tool==Toolbar.FREEROI ? 'Freehand    按住左键绘制，松开闭合' : 'Polygon    单击增加顶点，双击闭合')
        def hint = new JLabel(instructions)
        bar(new JLabel('滚轮缩放，中键或 Shift + 拖动平移。'))
        if (state.current!=null) imp.setRoi(state.current)
        bar(status,visible)
        bar(hint)
        def zoomLabel = new JLabel('当前 100.0%')
        zoomLabel.preferredSize = new java.awt.Dimension(zoomLabel.preferredSize.width.intValue()+28,zoomLabel.preferredSize.height.intValue())
        def wheel=canvas
        canvas.zoomText=zoomLabel
        def steps = zoomSteps7()
        def stepBox = new JComboBox(steps.collect{ it.toString()+'%' } as String[])
        stepBox.name='wheelStep'
        int lastStep=(int)ij.Prefs.get('roiFindMax.wheelPercent',10d)
        stepBox.selectedIndex=steps.indexOf(steps.contains(lastStep) ? lastStep : 10)
        wheel.percent=steps[stepBox.selectedIndex]
        stepBox.addActionListener {
            wheel.percent=steps[stepBox.selectedIndex]
            ij.Prefs.set('roiFindMax.wheelPercent',wheel.percent as double)
        }
        def overview = new JButton('显示全图')
        overview.addActionListener { wheel.overview() }
        bar(new JLabel('每格缩放'),stepBox,zoomLabel,overview)
        bar(accept,reset,undo)
        bar(select,change)
        bar(back,save,saveEnd,skip,exit)
        def refresh = {
            int n = regions.size()
            boolean done = n==names.size()
            String pending=names.find { !regions.containsKey(it) }
            status.text = done ? (dirty ? '已记录全部 '+n+' 个区域，请保存' : '已载入 '+n+' 个区域，可选区重画') :
                '请绘制  '+(names.indexOf(pending)+1)+' / '+names.size()+'     '+pending
            canvas.readyForTrace=!done && imp.roi==null
            accept.enabled = !done
            reset.enabled = !done
            undo.enabled = n>0
            save.enabled = done
            saveEnd.enabled = done
            change.enabled=done
            select.enabled=done
            if (done && select.itemCount==0) names.each { select.addItem(it) }
            def view = new Overlay()
            if (visible.selected) {
                regions.values().each { roi -> view.add(roi) }
                view.drawLabels(true)
                view.drawNames(true)
                view.setLabelColor(Color.YELLOW)
            }
            imp.setOverlay(view)
            List marks=visible.selected ? regions.values().toList() : []
            if (imp.roi!=null) {
                def current=detachedCopy(imp.roi)
                current.setStrokeColor(Color.YELLOW)
                marks.add(current)
            }
            canvas.overlay(marks)
            IJ.setTool(tool)
            dialog.rootPane.defaultButton = done ? save : accept
            dialog.pack()
        }
        canvas.onROI={ Roi r ->
            imp.setRoi(r)
            refresh()
        }
        visible.addActionListener { refresh() }
        def clearCurrent = {
            canvas.cancel()
            imp.deleteRoi()
        }
        reset.addActionListener { clearCurrent(); refresh() }
        change.addActionListener {
            if (!change.enabled) return
            clearCurrent()
            regions.remove(select.selectedItem)
            dirty=true
            refresh()
        }
        undo.addActionListener {
            if ((imp.roi!=null || (canvas.active())) && JOptionPane.showConfirmDialog(dialog,
                    '放弃当前选区并重画上一区？','重画',JOptionPane.YES_NO_OPTION)!=JOptionPane.YES_OPTION) return
            clearCurrent()
            regions.remove(regions.keySet().toList().last())
            dirty=true
            refresh()
        }
        accept.addActionListener {
            Roi current = imp.roi
            if (!current?.isArea() || current.state!=Roi.NORMAL) {
                JOptionPane.showMessageDialog(dialog,clickTrace ? '请单击开始描边，再单击闭合区域。' :
                    '请先画完一个闭合区域。Polygon 需要双击闭合。')
                return
            }
            def b = current.bounds
            if (b.x<0 || b.y<0 || b.x+b.width>imp.width || b.y+b.height>imp.height ||
                b.width<=0 || b.height<=0 || (current.mask!=null && countMask((byte[])current.mask.pixels)==0)) {
                JOptionPane.showMessageDialog(dialog,'区域超出图像或面积为零，请重画。')
                return
            }
            Roi region = detachedCopy(current)
            String label = names.find { !regions.containsKey(it) }
            dirty=true
            region.setName(label)
            region.setPosition(0)
            region.setStrokeWidth(1)
            region.setStrokeColor(Color.CYAN)
            regions[label] = region
            imp.deleteRoi()
            refresh()
        }
        def finish = { boolean persist, boolean stop, boolean stopAfter=false ->
            if (ui.finished) return
            boolean unsaved = dirty || imp.roi!=null || (canvas.active())
            if (!persist && (unsaved || (stop && otherDrafts>0))) {
                def message = stop ? '下次会回到当前图片。确认退出并放弃未保存的区域和暂存草稿？' : '确认放弃本图未保存的改动并跳过？'
                if (JOptionPane.showConfirmDialog(dialog,message,'确认',JOptionPane.YES_NO_OPTION)!=JOptionPane.YES_OPTION) return
            }
            Map ordered=[:]
            if (persist) names.each { name -> ordered[name]=detachedCopy(regions[name]) }
            ui.finished=true
            response.offer([stop:stop,next:index+1,regions:persist ? ordered : null,stopAfter:stopAfter])
        }
        back.addActionListener {
            if (index==0 || ui.finished) return
            if ((canvas.active()) || (imp.roi!=null && imp.roi.state!=Roi.NORMAL)) {
                JOptionPane.showMessageDialog(dialog,'请先完成当前轮廓，或点“重画当前区”清除未闭合的线。')
                return
            }
            Map draft=null
            if (dirty || imp.roi!=null) {
                draft=[regions:regions.collectEntries { name,roi -> [(name):detachedCopy(roi)] },
                       current:detachedCopy(imp.roi),dirty:dirty]
            }
            ui.finished=true
            response.offer([stop:false,next:index-1,draft:draft])
        }
        save.addActionListener { if (regions.size()==names.size()) finish(true,false) }
        saveEnd.addActionListener {
            if (otherDrafts>0 && JOptionPane.showConfirmDialog(dialog,'其他图片仍有未保存的暂存草稿。确认只保存本图并退出？',
                '确认',JOptionPane.YES_NO_OPTION)!=JOptionPane.YES_OPTION) return
            if (regions.size()==names.size()) finish(true,false,true)
        }
        skip.addActionListener { finish(false,false) }
        exit.addActionListener { finish(false,true) }
        dialog.addWindowListener(new WindowAdapter() {
            @Override void windowClosing(WindowEvent e) { finish(false,true) }
        })
        window.addWindowListener(new WindowAdapter() {
            @Override void windowClosing(WindowEvent e) { finish(false,true) }
            @Override void windowClosed(WindowEvent e) {
                if (!ui.finished) response.offer([stop:true])
            }
        })
        dialog.contentPane=panel
        refresh()
        ui.placement = new RoiPanelLocation('drawing')
        window.setBounds(RoiPanelLocation.usable(window.graphicsConfiguration))
        window.visible=true
        canvas.overview()
        ui.placement.attach(dialog,window.graphicsConfiguration)
        dialog.visible=true
        ui.dialog=dialog
        ui.window=window
    }
    try {
        return response.take()
    } finally {
        SwingUtilities.invokeAndWait {
            ui.finished=true
            ui.placement.remember(ui.dialog)
            ui.dialog.removeComponentListener(ui.placement)
            ui.dialog.dispose()
            imp.changes=false
            ui.window.dispose()
        }
    }
}

void runReview(List items, Map config, File outputFolder, Closure writeExcel) {
    def checked = [] as Set
    int index = 0
    while (index >= 0 && index < items.size()) {
        def item = items[index]
        def prepared = prepareImage(item.file, config)
        def display = prepared.display
        try {
            def outlines = readRegions(item.roi, display)
            File result = resultFile(outputFolder, item.file, config.detection as int)
            def input = [image:item.file.canonicalPath, roi:item.roi.canonicalPath, channel:config.detection,
                         despeckle:config.passes, prominence:config.prominence, exclude:config.exclude,
                         size:item.file.length(), modified:item.file.lastModified(),
                         roiSize:item.roi.length(), roiModified:item.roi.lastModified()]
            def prior = readPrior(result)
            def baseline = prepared.baseline
            def marks = baseline
            if (prior != null) {
                if (prior.input != input) {
                    throw new IOException('现有复核 ZIP 的来源或检测参数不同：' + result.absolutePath + '\n请改用新的输出目录。')
                }
                marks = prior.points.collect { new Point(it[0] as int, it[1] as int) }
            }
            def reply = editImage(display, outlines, marks, baseline, items, index, checked.size(), prior != null)
            if (reply.save) {
                def rows = buildRows(input, item.file.name, outlines, baseline, reply.points, display.calibration)
                def metadata = [input:input, points:reply.points.collect { [(int)it.x, (int)it.y] }, rows:rows]
                saveReview(result, outlines, reply.points, metadata)
                exportCsv(items, outputFolder, config.detection as int)
                if (writeExcel == null) checked.add(index)
                while (writeExcel != null) {
                    try {
                        writeExcel(rows)
                        checked.add(index)
                        break
                    } catch (IOException e) {
                        boolean retry = IJ.showMessageWithCancel('ROI 已保存，Excel 写入失败',
                            e.message + '\n请退出 Excel 单元格编辑模式并切回 Fiji。\n确定：重试。取消：结束本次复核，重新运行可载入修正点后再次写入。')
                        if (!retry) return
                    }
                }
            }
            index = reply.next
        } finally {
            display.close()
        }
    }
    IJ.log('Find Maxima 本次已保存：' + checked.size() + ' 张。')
}

File resultFile(File outputFolder, File source, int channel) {
    new File(outputFolder, source.name + '_C' + channel + '_FindMax_Reviewed.zip')
}

void exportCsv(List items, File outputFolder, int channel) {
    List headers = ['Image path','Image','ROI','Count channel','Despeckle passes','Prominence',
                    'Auto count','Corrected count','Area px2','Area mm2','Corrected per mm2']
    List rows = [headers]
    items.each { item ->
        def saved = readPrior(resultFile(outputFolder, item.file, channel))
        if (saved != null && saved.input.image == item.file.canonicalPath) rows.addAll(saved.rows)
    }
    csvTable(new File(outputFolder, 'FindMax_Reviewed_C' + channel + '.csv'), rows)
    List records = rows.drop(1)
    def labels = records.collect { it[2] }.findAll { it != '全图' }.unique()
    def metrics = [7:' corrected',6:' auto',9:' mm2',10:' per mm2']
    def headersWide = ['Image','Channel','Whole image corrected','Whole image auto']
    metrics.each { col,suffix -> headersWide.addAll(labels.collect { it+suffix }) }
    List wide = [headersWide]
    records.groupBy { it[0] }.each { path, data ->
        def byRegion = data.collectEntries { [(it[2]):it] }
        def full = byRegion['全图']
        List line = [full[1],full[3],full[7],full[6]]
        metrics.each { col,suffix ->
            line.addAll(labels.collect { label -> byRegion[label]?.getAt(col) })
        }
        wide.add(line)
    }
    csvTable(new File(outputFolder, 'FindMax_Wide_C'+channel+'.csv'),wide)
}

void csvTable(File destination, List rows) {
    String csv = rows.collect { row ->
        row.collect { value ->
            String cell = value == null ? '' : value.toString()
            if (value instanceof CharSequence && cell ==~ /(?s)^[=+@\-].*/) cell = "'" + cell
            '"' + cell.replace('"', '""') + '"'
        }.join(',')
    }.join('\r\n') + '\r\n'
    atomicWrite(destination) { it.setText('\uFEFF' + csv, 'UTF-8') }
}

Map readPrior(File file) {
    if (!file.isFile()) return null
    new ZipFile(file).withCloseable { archive ->
        def entry = archive.getEntry('review.json')
        if (entry == null) throw new IOException('现有 ZIP 缺少复核记录：' + file.absolutePath)
        return archive.getInputStream(entry).withCloseable { new JsonSlurper().parse(it, 'UTF-8') }
    }
}

void saveReview(File target, Map outlines, List points, Map metadata) {
    Map<String, byte[]> entries = ['review.json':JsonOutput.toJson(metadata).getBytes('UTF-8')]
    outlines.values().eachWithIndex { Roi roi, int index ->
        entries[sprintf('region_%03d.roi', index + 1)] = RoiEncoder.saveAsByteArray(roi)
    }
    if (points) {
        def roi = renderPoints(points)
        roi.setName('Corrected_Maxima')
        entries['Corrected_Maxima.roi'] = RoiEncoder.saveAsByteArray(roi)
    }
    atomicWrite(target) { file -> writeZip(file, entries) }
}

List buildRows(Map input, String name, Map outlines, List baseline, List points, def cal) {
    Map units = ['µm':1d, 'μm':1d, 'um':1d, 'micron':1d, 'microns':1d, 'mm':1000d, 'nm':0.001d]
    def ux = units[cal.getXUnit().toLowerCase(Locale.ROOT)]
    def uy = units[cal.getYUnit().toLowerCase(Locale.ROOT)]
    def pixelArea = ux != null && uy != null && cal.pixelWidth > 0 && cal.pixelHeight > 0 ?
        cal.pixelWidth * cal.pixelHeight * ux * uy / 1e6d : null
    def scale = { int pixels -> pixelArea == null ? null : pixelArea * pixels }
    def rows = [[input.image, name, '全图', input.channel, input.despeckle, input.prominence,
                 baseline.size(), points.size(), null, null, null]]
    outlines.each { label, roi ->
        def b = roi.bounds
        int left = (int) b.getX(), top = (int) b.getY(), width = (int)b.getWidth(), height = (int)b.getHeight()
        byte[] mask = (byte[])roi.mask?.pixels
        int pixels = mask == null ? width * height : countMask(mask)
        if (pixels <= 0) throw new IOException('区域 ROI 面积为零：' + label)
        def inside = { Point p ->
            int x = (int)p.getX() - left, y = (int)p.getY() - top
            x >= 0 && x < width && y >= 0 && y < height && (mask == null || mask[y * width + x] != 0)
        }
        int corrected = points.count(inside)
        def area = scale(pixels)
        rows.add([input.image, name, label, input.channel, input.despeckle, input.prominence,
                  baseline.count(inside), corrected, pixels, area, area == null ? null : corrected / area])
    }
    return rows
}

@groovy.transform.CompileStatic
int countMask(byte[] mask) {
    int n = 0
    for (byte pixel : mask) if (pixel != 0) n++
    return n
}

Map excel(File bridge, File payload, Map request) {
    payload.setText(JsonOutput.toJson(request), 'UTF-8')
    def powershell = new File(System.getenv('WINDIR') ?: 'C:/Windows',
        'System32/WindowsPowerShell/v1.0/powershell.exe')
    if (!powershell.isFile()) throw new IOException('实时写入 Excel 需要 Windows 桌面版 Microsoft Excel。')
    def process = new ProcessBuilder(powershell.absolutePath, '-NoLogo', '-NoProfile', '-NonInteractive',
        '-WindowStyle', 'Hidden', '-ExecutionPolicy', 'Bypass', '-File', bridge.absolutePath,
        payload.absolutePath).redirectErrorStream(true).start()
    def result = new StringBuffer()
    Thread reader = Thread.startDaemon { result.append(process.inputStream.getText('UTF-8')) }
    if (!process.waitFor(25, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        throw new IOException('Excel 响应超时。请关闭 Excel 的对话框或结束单元格编辑。')
    }
    reader.join()
    if (process.exitValue() != 0) throw new IOException(result.toString().trim())
    String json = result.toString().readLines().find { it.startsWith('FIJI_JSON:') }
    if (!json) throw new IOException('Excel returned no write confirmation.')
    return (Map)new JsonSlurper().parseText(json.substring('FIJI_JSON:'.size()))
}

Map editImage(ImagePlus imp, Map outlines, List savedPoints, List baseline, List images,
              int index, int countReviewed, boolean saved) {
    def response = new LinkedBlockingQueue<Map>()
    def state = new PointEdits(savedPoints)
    def ui = [:]
    SwingUtilities.invokeAndWait {
        def overlay = new Overlay()
        outlines.values().each { Roi outline ->
            outline.setStrokeColor(Color.CYAN)
            outline.setStrokeWidth(1)
            overlay.add(outline)
        }
        def status = new JLabel()
        def showRois = new JCheckBox('显示脑区边界', true)
        def showPoints = new JCheckBox('显示检测点', true)
        def original = new JCheckBox('查看自动计数', false)
        def refresh = {
            def view = showRois.selected ? overlay.duplicate() : new Overlay()
            def points = original.selected ? baseline : state.points
            if (showPoints.selected && points) view.add(renderPoints(points))
            imp.setOverlay(view)
            status.setText(sprintf('%d / %d   已复核 %d   自动 %d   当前 %d%s',
                index + 1, images.size(), countReviewed, baseline.size(), state.points.size(), saved ? '   此图已保存' : ''))
        }
        def canvas = new ReviewCanvas(imp, { int x, int y, boolean delete, double zoom ->
            if (original.selected || !showPoints.selected) return
            if (delete) state.removeNear(x, y, 12d / zoom)
            else state.add(x, y)
            refresh()
        })
        IJ.setTool('multipoint')
        def window = new ImageWindow(imp, canvas)
        imp.setTitle(images[index].file.name)
        def dialog = new JDialog(window, 'Find Maxima 人工复核', false)
        dialog.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE)

        def complete = { int next, boolean persist ->
            if (!persist && state.hasChanges()) {
                int choice = JOptionPane.showConfirmDialog(dialog, '当前图有未保存的改动。是否保存后继续？',
                    '保存改动', JOptionPane.YES_NO_CANCEL_OPTION)
                if (choice == JOptionPane.CANCEL_OPTION || choice == JOptionPane.CLOSED_OPTION) return
                persist = choice == JOptionPane.YES_OPTION
            }
            response.offer([next: next, save: persist, points: new ArrayList(state.points)])
        }
        dialog.addWindowListener(new WindowAdapter() {
            @Override void windowClosing(WindowEvent event) { complete(-1, false) }
        })
        window.addWindowListener(new WindowAdapter() {
            @Override void windowClosed(WindowEvent event) {
                if (!ui.finished) complete(-1, false)
            }
        })
        def panel = new JPanel()
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS))
        def top = new JPanel(new FlowLayout(FlowLayout.LEFT))
        top.add(status)
        top.add(new JLabel('左键补点，右键删最近点。按空格拖动，放大镜工具缩放。'))
        panel.add(top)
        def options = new JPanel(new FlowLayout(FlowLayout.LEFT))
        [showPoints, showRois, original].each { box ->
            options.add(box)
            box.addActionListener { refresh() }
        }
        def addButton = { JPanel row, String label, Closure action ->
            def button = new JButton(label)
            button.addActionListener { action() }
            row.add(button)
            button
        }
        addButton(options, '撤销') { state.undo(); refresh() }
        addButton(options, '继续点编辑') { IJ.setTool('multipoint') }
        addButton(options, '恢复自动检测点') { state.replace(baseline); refresh() }
        panel.add(options)
        def nav = new JPanel(new FlowLayout(FlowLayout.LEFT))
        def jump = new JComboBox(images.collect { it.file.name } as String[])
        jump.selectedIndex = index
        nav.add(jump)
        addButton(nav, '前往该图') { if (jump.selectedIndex != index) complete(jump.selectedIndex, false) }
        addButton(nav, '跳过') { complete(index + 1, false) }
        def saveButton = addButton(nav, '保存并下一张') { complete(index + 1, true) }
        addButton(nav, '退出') { complete(-1, false) }
        panel.add(nav)
        dialog.setContentPane(panel)
        dialog.rootPane.defaultButton = saveButton
        dialog.pack()
        ui.placement = new RoiPanelLocation('review')
        fitPreview(window,canvas,dialog,ui.placement)
        refresh()
        dialog.setVisible(true)
        ui.dialog = dialog
        ui.window = window
    }
    Map result = response.take()
    SwingUtilities.invokeAndWait {
        ui.finished = true
        ui.placement.remember(ui.dialog)
        ui.dialog.removeComponentListener(ui.placement)
        ui.dialog.dispose()
        imp.changes = false
        ui.window.close()
    }
    return result
}

class ReviewCanvas extends ImageCanvas {
    private final Closure edit
    private boolean nativeAction

    ReviewCanvas(ImagePlus imp, Closure edit) {
        super(imp)
        this.edit = edit
    }

    @Override void mousePressed(MouseEvent event) {
        nativeAction = IJ.spaceBarDown() || Toolbar.getToolId() in [Toolbar.MAGNIFIER, Toolbar.HAND]
        if (nativeAction) {
            super.mousePressed(event)
            return
        }
        if (SwingUtilities.isLeftMouseButton(event) || SwingUtilities.isRightMouseButton(event)) {
            int x = offScreenX(event.x)
            int y = offScreenY(event.y)
            if (x >= 0 && y >= 0 && x < imp.width && y < imp.height) {
                edit(x, y, SwingUtilities.isRightMouseButton(event), magnification)
            }
        }
    }

    @Override void mouseReleased(MouseEvent event) { if (nativeAction) super.mouseReleased(event) }
    @Override void mouseDragged(MouseEvent event) { if (nativeAction) super.mouseDragged(event) }
    @Override void mouseClicked(MouseEvent event) { if (nativeAction) super.mouseClicked(event) }
}

class PointEdits {
    final List<Point> initial
    final List<Point> points
    private final Deque<List<Point>> history = new ArrayDeque<>()

    PointEdits(List<Point> initial) {
        this.initial = new ArrayList<>(initial)
        this.points = new ArrayList<>(initial)
    }

    boolean hasChanges() { points.toSet() != initial.toSet() }

    void add(int x, int y) {
        Point point = new Point(x, y)
        if (!points.contains(point)) {
            snapshot()
            points.add(point)
        }
    }

    void removeNear(int x, int y, double radius) {
        int nearest = -1
        double best = radius * radius
        for (int i = 0; i < points.size(); i++) {
            double distance = points[i].distanceSq(x, y)
            if (distance <= best) {
                nearest = i
                best = distance
            }
        }
        if (nearest >= 0) {
            snapshot()
            points.remove(nearest)
        }
    }

    void replace(List<Point> values) {
        if (points != values) {
            snapshot()
            points.clear()
            points.addAll(values)
        }
    }

    void undo() {
        if (!history.isEmpty()) {
            points.clear()
            points.addAll(history.pop())
        }
    }

    private void snapshot() {
        if (history.size() >= 100) history.removeLast()
        history.push(new ArrayList<>(points))
    }
}

PointRoi renderPoints(List<Point> points) {
    def roi = new PointRoi(points.collect { it.x } as int[], points.collect { it.y } as int[], points.size())
    roi.setShowLabels(false)
    roi.setStrokeColor(Color.YELLOW)
    return roi
}

void atomicWrite(File destination, Closure write) {
    File temporary = Files.createTempFile(destination.parentFile.toPath(), '.writing_', '.tmp').toFile()
    try {
        write(temporary)
        try {
            Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
            Files.move(temporary.toPath(),destination.toPath(),StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(temporary.toPath())
    }
}

void writeZip(File target, Map<String, byte[]> parts) {
    target.withOutputStream { out ->
        new ZipOutputStream(out).withCloseable { zip ->
            parts.each { key, value ->
                zip.putNextEntry(new ZipEntry(key))
                zip.write(value)
                zip.closeEntry()
            }
        }
    }
}


String excelCode() {
    return '''
param([Parameter(Mandatory=$true)][string]$RequestFile)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
try {
    $req = Get-Content -LiteralPath $RequestFile -Encoding UTF8 -Raw | ConvertFrom-Json
    try { $excel = [Runtime.InteropServices.Marshal]::GetActiveObject('Excel.Application') }
    catch { throw 'Open a workbook in Windows desktop Excel and switch back to Fiji, then try again.' }
    if ($req.action -eq 'probe') {
        $book = $excel.ActiveWorkbook
        if ($null -eq $book) { throw 'No active Excel workbook.' }
        if ($book.ReadOnly) { throw 'The active workbook is read-only.' }
        'FIJI_JSON:' + (@{workbook = [string]$book.FullName} | ConvertTo-Json -Compress)
        exit 0
    }
    $book = $null
    foreach ($candidate in $excel.Workbooks) {
        if ($candidate.FullName -eq $req.workbook) { $book = $candidate; break }
    }
    if ($null -eq $book) { throw 'The target workbook is no longer open under the same name.' }
    if ($book.ReadOnly) { throw 'The target workbook is read-only.' }
    $headers = @('Image path','Image','ROI','Count channel','Despeckle passes','Prominence',
        'Auto count','Corrected count','Area px2','Area mm2','Corrected per mm2')
    $name = 'Fiji_FindMax'
    if ($req.areas) {
        $headers = @($req.headers)
        $name = 'Fiji_ROI_Areas'
    }
    $sheet = $null
    foreach ($candidate in $book.Worksheets) {
        if ($candidate.Name -eq $name) { $sheet = $candidate; break }
    }
    if ($null -eq $sheet) {
        $sheet = $book.Worksheets.Add()
        $sheet.Name = $name
        for ($col = 1; $col -le $headers.Length; $col++) {
            $sheet.Cells.Item(1,$col).Value2 = $headers[$col-1]
        }
        $sheet.Range($sheet.Cells.Item(1,1),$sheet.Cells.Item(1,$headers.Length)).Font.Bold = $true
        if ($req.areas) {
            $sheet.Range('A:A').ColumnWidth = 39
            $sheet.Range('B:B').ColumnWidth = 23
            $sheet.Range('C:C').ColumnWidth = 39
            for ($col=4; $col -le $headers.Length; $col++) {
                $sheet.Columns.Item($col).ColumnWidth = 19
                if ($col -le (3 + ($headers.Length - 3)/2)) {
                    $sheet.Columns.Item($col).NumberFormat = '0.000000'
                }
            }
        } else {
        $sheet.Range('A:A').ColumnWidth = 39
        $sheet.Range('B:C').ColumnWidth = 23
        $sheet.Range('D:K').ColumnWidth = 16
        $sheet.Range('J:J').NumberFormat = '0.0000'
        $sheet.Range('K:K').NumberFormat = '0.00'
        }
    } else {
        if ($req.areas -and ($sheet.Cells.Item(1,$sheet.Columns.Count).End(-4159).Column -ne $headers.Length)) {
            throw 'ROI names changed. Rename the old Fiji_ROI_Areas worksheet first.'
        }
        for ($col = 1; $col -le $headers.Length; $col++) {
            if ($sheet.Cells.Item(1,$col).Value2 -ne $headers[$col-1]) {
                throw 'The target sheet already exists with a different header. Rename that sheet or select another workbook.'
            }
        }
    }
    $last = $sheet.Cells.Item($sheet.Rows.Count,1).End(-4162).Row
    $byKey = @{}
    if ($last -ge 2) {
        $data = $sheet.Range("A2:D$last").Value2
        for ($i = 1; $i -lt $last; $i++) {
            if ($data[$i,1]) {
                $key = $data[$i,1] + [char]31 + $data[$i,3] + [char]31 + $data[$i,4]
                if ($req.areas) { $key = $data[$i,1] + [char]31 + $data[$i,3] }
                if ($byKey.ContainsKey($key)) { throw 'Duplicate existing image/ROI rows in the target sheet.' }
                $byKey[$key] = $i + 1
            }
        }
    }
    foreach ($values in $req.rows) {
        $key = $values[0] + [char]31 + $values[2] + [char]31 + $values[3]
        if ($req.areas) { $key = $values[0] + [char]31 + $values[2] }
        $row = $byKey[$key]
        if ($null -eq $row) { $last++; $row = $last; $byKey[$key] = $row }
        $sheet.Range("A${row}:C${row}").NumberFormat = '@'
        for ($col = 1; $col -le $headers.Length; $col++) {
            $value = $values[$col - 1]
            $cell = $sheet.Cells.Item($row,$col)
            if ($null -eq $value) { $cell.Value2 = $null }
            elseif ($col -le 3) { $cell.Value2 = [string]$value }
            else { $cell.Value2 = [double]$value }
        }
    }
    'FIJI_JSON:' + (@{workbook = [string]$book.FullName; written = @($req.rows).Count} | ConvertTo-Json -Compress)
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    exit 1
}
'''
}


// Fluorescence projects share a channel plan. A new plan gets its own folder.
File intZip(File folder,File src) { new File(folder,src.name+'_Intensity_ROIs.zip') }
File intState(File folder) { new File(folder,'Intensity_Progress.json') }
Map channelPalette() {
    ['蓝':Color.BLUE,'青':Color.CYAN,'红':Color.RED,'绿':Color.GREEN,'品红':Color.MAGENTA,
     '黄':Color.YELLOW,'白':Color.WHITE,'橙':Color.ORANGE]
}
List channelPlan(Map prefs) {
    (1..4).collect { i ->
        [id:i,name:['DAPI','EGFP','PV','cFos'][i-1],color:['蓝','青','红','绿'][i-1],
         draw:i==3,measure:i>=3,bg:i>=3,
         lo:(i==3 ? prefs.lo : i==4 ? prefs.lo4 : 0) ?: 0,
         hi:(i==3 ? prefs.hi : i==4 ? prefs.hi4 : 2000) ?: 2000]
    }
}
List channelsFor(Map cfg,String kind) { cfg.plan.findAll { it[kind] }.collect { it.id } }
String tag7(Map cfg,int c) { 'C'+c+' '+cfg.plan[c-1].name }
String roi7(Map cfg,int c,int n,boolean bg=false) {
    (bg?'BG_':'Cell_')+'C'+c+'_'+cfg.plan[c-1].name+'_'+n.toString().padLeft(3,'0')
}
boolean samePlan7(List plan) {
    plan.collect { [it.draw,it.measure,it.bg] }==channelPlan([:]).collect { [it.draw,it.measure,it.bg] }
}
void checkpoint7(File out,Map cfg,String next) {
    def data=[version:7,next:next,hold:cfg.hold,boundary:cfg.boundary,plan:cfg.plan]
    atomicWrite(intState(out)){tmp ->tmp.setText(JsonOutput.toJson(data),'UTF-8')}
}
Map read7(File file) { new JsonSlurper().parseText(file.getText('UTF-8')) as Map }

Map intensityOptions(File root,List files) {
    List folders=(root.listFiles() ?: []).findAll { it.directory }
    List refs=folders.findAll { it.name.startsWith('Drawn_ROIs_') }.collect { d ->
        [name:d.name,n:files.count{new File(d,it.name+'_ROIs.zip').isFile()}]
    }.findAll {it.n}.sort { a,b -> b.n<=>a.n ?: b.name<=>a.name }
    File old=new File(root,'PV_Intensity_C3_C4_v2')
    def oldFiles=files.findAll { new File(old,it.name+'_PV_ROIs.zip').isFile() }
    Map pref=oldFiles && new File(old,'Progress.json').isFile() ? read7(new File(old,'Progress.json')) : [:]
    List batches=folders.findAll {it.name.startsWith('Intensity_') && intState(it).isFile()}.sort {
        a,b ->intState(b).lastModified()<=>intState(a).lastModified()
    }.collect { d ->
        def cfg=read7(intState(d))
        [dir:d,cfg:cfg,label:'继续  '+d.name+'  ·  '+files.count{intZip(d,it).isFile()}+' / '+files.size()]
    }
    if (oldFiles) batches.add([legacy:true,dir:old,cfg:pref,label:'导入 PV V2 的 '+oldFiles.size()+' 张图并继续（C3、C4）'])
    batches.add([fresh:true,cfg:[:],label:'新建独立批次（自由设置通道）'])
    return onUI {
        def batch=new JComboBox(batches.collect {it.label} as String[])
        def start=new JComboBox(files.withIndex().collect { f,i -> (i+1)+' / '+files.size()+'  '+f.name } as String[])
        def first=new JButton('第一张未保存')
        def grid=new JPanel(new java.awt.GridLayout(0,8,7,6))
        ['通道','标记名称','圈细胞','测强度','画背景','伪彩','显示下限','显示上限'].each { grid.add(new JLabel(it)) }
        def controls=(1..4).collect { i ->
            def row=[name:new JTextField(9),draw:new JCheckBox(),measure:new JCheckBox(),bg:new JCheckBox(),
                color:new JComboBox(channelPalette().keySet() as String[]),lo:new JTextField(6),hi:new JTextField(6)]
            grid.add(new JLabel('C'+i))
            row.each { k,w -> w.name='C'+i+'_'+k;grid.add(w) }
            row.draw.addActionListener {
                if(row.draw.selected) row.measure.selected=true
                row.measure.enabled=batches[batch.selectedIndex].fresh==true && !row.draw.selected
            }
            row
        }
        def tool=new JComboBox(['Freehand · 单击开始，再单击闭合','Freehand · 按住左键，松开闭合'] as String[])
        def boundary=new JComboBox((['不显示参考边界']+refs.collect{it.name+'   '+it.n+' 张'}) as String[])
        def info=new JLabel()
        int gap=-1
        def rebuild=new JCheckBox('仅重建本批次统计表')
        def change={
            def b=batches[batch.selectedIndex]
            Map prev=b.cfg
            def plan=prev.plan ?: channelPlan(b.legacy ? pref : [:])
            controls.eachWithIndex { row,i ->
                Map ch=plan[i]
                ['draw','measure','bg'].each { k ->row[k].selected=ch[k]; row[k].enabled=b.fresh==true }
                row.measure.enabled=b.fresh==true && !ch.draw
                row.name.text=ch.name
                row.name.editable=b.fresh==true
                row.color.selectedItem=ch.color
                row.lo.text=ch.lo.toString()
                row.hi.text=ch.hi.toString()
            }
            gap=files.findIndexOf { f -> b.fresh || (b.legacy ? !oldFiles.contains(f) : !intZip(b.dir,f).isFile()) }
            int pos=files.findIndexOf { it.name==prev.next }
            start.selectedIndex=pos>=0 ? pos : Math.max(0,gap)
            first.enabled=gap>=0
            tool.selectedIndex=prev.hold==true ? 1 : 0
            boundary.selectedIndex=prev.containsKey('boundary') ? 1+refs.findIndexOf{it.name==prev.boundary} : (refs ? 1 : 0)
            rebuild.selected=false
            rebuild.enabled=!b.fresh
            info.text=b.fresh ? '新批次可改名称与测量组合。按通道号区分同名标记。' :
                '沿用已保存的测量定义。修改名称或勾选组合，请在顶部切换到「新建独立批次」。'
        }
        batch.addActionListener { change() }
        first.addActionListener { if(gap>=0) start.selectedIndex=gap }
        change()
        def prompt=['批次',batch,info,Box.createVerticalStrut(5),grid,
            '圈细胞  ·  在该通道独立描边。测强度  ·  在所有已圈的细胞中读取该通道。',
            '画背景  ·  每个勾选通道画 3 圈。可单独测背景。未画背景的通道只输出原值。',
            '显示只用最大投影。各通道逐层测量，按每颗细胞的最高原始均值选层。',
            '起始图片',start,first,'绘制工具',tool,'参考区域（只显示，不裁切）',boundary,rebuild] as Object[]
        while(true) {
            if (JOptionPane.showConfirmDialog(IJ.getInstance(),prompt,'荧光强度 · 四通道设置',
                JOptionPane.OK_CANCEL_OPTION,JOptionPane.PLAIN_MESSAGE)!=JOptionPane.OK_OPTION) return null
            try {
                Map b=batches[batch.selectedIndex]
                def plan=controls.withIndex().collect { row,i ->
                    def name=row.name.text.trim()
                    if (!name || name.size()>32 || name==~/.*[\\\/:*?"<>|\p{Cntrl}].*/ || name==~/^[=+\-@].*/)
                        throw new IllegalArgumentException('C'+(i+1)+' 名称请填写 1–32 个字符，避免文件名特殊字符。')
                    double lo=Double.parseDouble(row.lo.text.trim()),hi=Double.parseDouble(row.hi.text.trim())
                    if (!(0<=lo && lo<hi && hi<=65535)) throw new IllegalArgumentException('检查 C'+(i+1)+' 显示上下限。')
                    [id:i+1,name:name,draw:row.draw.selected,measure:row.measure.selected,bg:row.bg.selected,
                        lo:lo,hi:hi,color:row.color.selectedItem]
                }
                if (!plan.any{it.draw || it.bg}) throw new IllegalArgumentException('请勾选至少一个圈细胞或画背景通道。')
                if (!plan.any{it.draw} && plan.any{it.measure})
                    throw new IllegalArgumentException('只测背景时请取消所有“测强度”勾选。测细胞时需有一个圈细胞通道。')
                File out=b.dir
                if (b.fresh || b.legacy) {
                    String stem='Intensity_'+new java.text.SimpleDateFormat('yyyyMMdd_HHmmss').format(new Date())
                    out=new File(root,stem)
                    int serial=1
                    while(out.exists()) out=new File(root,stem+'_'+(++serial))
                }
                return [plan:plan,hold:tool.selectedIndex==1,boundary:boundary.selectedIndex ? refs[boundary.selectedIndex-1].name : null,
                   index:start.selectedIndex,out:out,legacy:b.legacy ? old : null,onlyTable:rebuild.selected]
            } catch(NumberFormatException e) {JOptionPane.showMessageDialog(IJ.getInstance(),'显示上下限请填写数字。')}
              catch(IllegalArgumentException e) {JOptionPane.showMessageDialog(IJ.getInstance(),e.message)}
        }
    }
}

Map openIntensity(File src,Map cfg) {
    def im=openMicroscopy(src)
    try {
        List active=cfg.plan.findAll { it.measure || it.draw || it.bg }.collect{it.id}
        if(im.nChannels<active.max() || !(im.bitDepth in [8,16]))
            throw new IOException(src.name+' 需要通道 C'+active.max()+'，且为 8 或 16 位原始图。')
        Map raw=[title:src.name,w:im.width,h:im.height,z:im.nSlices,planes:[:],preview:[:],refs:[:]]
        for(int c:active) {
            def planes=(1..im.nSlices).collect { z ->
                def ip=im.stack.getProcessor(im.getStackIndex(c,z,1))
                im.bitDepth==8 ? ip.convertToShort(false).pixels : ip.pixels
            }
            raw.planes[c]=planes
            if(cfg.plan[c-1].draw || cfg.plan[c-1].bg) raw.preview[c]=preview7(planes,im.width*im.height)
        }
        if(cfg.boundary) {
            File ref=new File(new File(src.parentFile,cfg.boundary),src.name+'_ROIs.zip')
            if(ref.isFile()) raw.refs=readRegions(ref,im)
            else IJ.log('没有匹配参考边界  '+src.name)
        }
        raw
    } finally { im.close() }
}
@groovy.transform.CompileStatic
short[] preview7(List planes,int n) {
    short[] result=new short[n]
    for(Object p:planes) {
        short[] a=(short[])p
        for(int i=0;i<n;i++) if((a[i]&65535)>(result[i]&65535)) result[i]=a[i]
    }
    result
}


Map decodeCells(File zip) {
    Map rois=[:]
    new ZipFile(zip).withCloseable { z ->
        z.entries().each { entry ->
            if (entry.name.endsWith('.roi')) {
                def r=new RoiDecoder(z.getInputStream(entry).withCloseable{it.bytes},entry.name).getRoi()
                if (!r?.isArea()) throw new IOException('无效 ROI '+entry.name)
                String key=entry.name.substring(0,entry.name.length()-4)
                if (rois.containsKey(key)) throw new IOException('重复 ROI '+key)
                r.setPosition(0)
                r.setName(key)
                rois[key]=r
            }
        }
    }
    rois
}


@groovy.transform.CompileStatic
List stats7(Roi r,int w,int h,short[] pixels) {
    java.awt.Rectangle box=r.getBounds()
    int x=box.@x,y=box.@y,nx=box.@width,ny=box.@height
    if (!r.isArea() || x<0 || y<0 || nx<=0 || ny<=0 || x+nx>w || y+ny>h)
        throw new IOException('请在图像内画一个闭合区域。')
    def mask=r.getMask()
    byte[] m=mask==null ? null : (byte[])mask.getPixels()
    long sum=0L
    int n=0,peak=0
    for(int j=0;j<ny;j++) for(int i=0;i<nx;i++) {
        if (m!=null && m[j*nx+i]==0) continue
        int v=pixels[(y+j)*w+x+i]&65535
        sum+=v
        if(v>peak) peak=v
        n++
    }
    if (!n) throw new IOException('该轮廓没有覆盖像素，请重画。')
    [n,sum/(double)n,peak,sum]
}
Map readRecord7(File zip,File src,Map cfg,boolean legacy=false) {
    new ZipFile(zip).withCloseable { z ->
        def entry=z.getEntry('measurements.json')
        if(!entry) throw new IOException('缺少定量数据  '+zip.name)
        def d=new JsonSlurper().parseText(z.getInputStream(entry).withCloseable {it.getText('UTF-8')})
        if (d.version!=(legacy ? 2 : 7) || d.file!=src.name || d.length!=src.length() || d.modified!=src.lastModified())
            throw new IOException('原图与测量记录不一致，请检查 '+src.name)
        if(!legacy && d.schema!=cfg.plan.collect{[it.name,it.draw,it.measure,it.bg]})
            throw new IOException('该记录属于另一套通道设置  '+zip.name)
        if(z.size()!=1+d.cells.size()+d.bg.size()) throw new IOException('ROI 数量不符 '+zip.name)
        d
    }
}
Map restore7(File zip,Map cfg,boolean legacy=false) {
    Map cells=channelsFor(cfg,'draw').collectEntries {[(it):[]]}
    List bg=[]
    if(zip.isFile()) {
        def rois=decodeCells(zip)
        cells.each { c,items ->
            def prefix=legacy ? 'PV_' : 'Cell_C'+c+'_'
            items.addAll(rois.findAll { k,v -> k.startsWith(prefix) }.values())
        }
        bg.addAll(rois.findAll { k,v -> k.startsWith('BG_C') }.values())
        if(cells.values().flatten().size()+bg.size()!=rois.size()) throw new IOException('不识别的 ROI '+zip.name)
    }
    [cells:cells,bg:bg]
}
List queue7(Map cfg) {channelsFor(cfg,'bg').collectMany { c -> [c,c,c] }}
Map save7(File dest,File src,Map cfg,Map raw,Map cells,List bg) {
    def schedule=queue7(cfg)
    if(bg.size()!=schedule.size() && (bg || cells.values().any{it})) throw new IOException('各通道背景数量不完整。')
    Map entries=[:]
    Map rec=[version:7,file:src.name,length:src.length(),modified:src.lastModified(),z:raw.z,w:raw.w,h:raw.h,
      schema:cfg.plan.collect{[it.name,it.draw,it.measure,it.bg]},cells:[],bg:[]]
    def encode={ String name,Roi r ->
        r.setName(name)
        r.setPosition(0)
        def bytes=RoiEncoder.saveAsByteArray(r)
        entries[name+'.roi']=bytes
        new RoiDecoder(bytes,name+'.roi').getRoi()
    }
    def measured=channelsFor(cfg,'measure')
    cells.each { c,items ->
        items.eachWithIndex { r,i ->
            String name=roi7(cfg,c,i+1)
            Roi roi=encode(name,r)
            Map values=[:]
            for(int k:measured) {
                values['C'+k]=raw.planes[k].collect { p -> stats7(roi,raw.w,raw.h,p) }
            }
            rec.cells.add([id:name,source:c,values:values])
        }
    }
    bg.eachWithIndex { r,i ->
        int c=schedule[i]
        String name=roi7(cfg,c,i%3+1,true)
        Roi roi=encode(name,r)
        def values=raw.planes[c].collect { p -> stats7(roi,raw.w,raw.h,p) }
        rec.bg.add([id:name,c:c,area:values[0][0],means:values.collect{it[1]}])
    }
    entries['measurements.json']=JsonOutput.toJson(rec).getBytes('UTF-8')
    atomicWrite(dest){ tmp ->
        writeZip(tmp,entries)
        readRecord7(tmp,src,cfg)
        if(decodeCells(tmp).size()!=entries.size()-1) throw new IOException('ROI 回读失败 '+src.name)
    }
    rec
}
int brightest7(List profile) {
    int top=0
    for(int j=1;j<profile.size();j++) if(profile[j][3]>profile[top][3]) top=j
    top
}
List means7(List vals,int columns) {
    [vals.size()]+(0..<columns).collect { k ->
        def valid=vals.collect{it[k]}.findAll{it!=null}
        valid ? valid.sum()/(double)valid.size() : null
    }
}
Map tables7(List files,Map data,Map cfg) {
    List drawn=channelsFor(cfg,'draw'), measured=channelsFor(cfg,'measure'),background=channelsFor(cfg,'bg')
    def id=['组别','小鼠','脑片','侧别','图片']
    def wide={ List labels -> measured.collectMany{ c -> labels.collect{tag7(cfg,c)+' '+it} } }
    def source=['轮廓来源']
    def stats=['细胞数']+wide(['原均值','校正值','参考层原均值','参考层校正值'])
    List cells=[id+source+['细胞 ROI','面积 px²','参考 Z']+wide(['最亮 Z','原均值','同层背景','校正值','参考层原均值','参考层背景','参考层校正值'])]
    List layers=[id+source+['细胞 ROI','Z 层']+wide(['原均值','同层背景','校正值','峰值','像素值总和','最亮层'])]
    List bg=[id+['通道','Z 层','背景1 面积 px²','背景1 均值','背景2 面积 px²','背景2 均值','背景3 面积 px²','背景3 均值','三圈等权均值']]
    List images=[id+['状态','Z 层数']+source+stats+['ROI 文件']]
    List mice=[['组别','小鼠','已完成图数','总图数']+source+stats]
    Map groups=[:]
    for(File f:files) {
        List key=identityPV(f.name)
        List base=key+[f.name]
        if (!groups.containsKey(key[1])) groups[key[1]]=[name:key[0],total:0,done:0,rows:drawn.collectEntries{[(it):[]]}]
        def group=groups[key[1]]
        group.total++
        def rec=data[f.name]
        if(!rec) {images.add(base+['未保存']);continue}
        group.done++
        Map backgroundMeans=[:]
        for(int c:background) {
            def triple=rec.bg.findAll{it.c==c}
            if(!triple) continue
            if(triple.size()!=3) throw new IOException('背景不足三圈 '+f.name)
            List means=[]
            for(int j=0;j<rec.z;j++) {
                List row=base+[tag7(cfg,c),j+1]
                double total=0d
                for(def circle:triple) {
                    double v=circle.means[j] as double
                    row.addAll([circle.area,v])
                    total+=v
                }
                double mean=total/3d
                means.add(mean)
                bg.add(row+[mean])
            }
            backgroundMeans[c]=means
        }
        String filename=f.name+'_Intensity_ROIs.zip'
        if (!drawn) images.add(base+['已保存',rec.z,'仅背景',null,filename])
        for(int d:drawn) {
            List values=[]
            for(def cell:rec.cells.findAll{it.source==d}) {
                def reference=cell.values['C'+d]
                int anchor=brightest7(reference)
                List prefix=base+[tag7(cfg,d),cell.id]
                List row=prefix+[reference[0][0],anchor+1]
                List single=[]
                List detail=(1..rec.z).collect{ j -> prefix+[j] }
                for(int c:measured) {
                    def profile=cell.values['C'+c]
                    int peak=brightest7(profile)
                    def offsets=backgroundMeans[c]
                    def b=offsets ? offsets[peak] : null
                    def paired=offsets ? offsets[anchor] : null
                    double v=profile[peak][1] as double, at=profile[anchor][1] as double
                    def net=b==null ? null : v-b
                    def same=paired==null ? null : at-paired
                    row.addAll([peak+1,v,b,net,at,paired,same])
                    single.addAll([v,net,at,same])
                    profile.eachWithIndex { s,j ->
                        def value=s[1] as double
                        detail[j].addAll([value,offsets ? offsets[j] : null,offsets ? value-offsets[j] : null,s[2],s[3],j==peak?'是':''])
                    }
                }
                layers.addAll(detail)
                cells.add(row)
                values.add(single)
            }
            group.rows[d].addAll(values)
            images.add(base+['已保存',rec.z,tag7(cfg,d)]+means7(values,4*measured.size())+[filename])
        }
    }
    groups.each { mouse,g ->
        drawn.each{ d -> mice.add([g.name,mouse,g.done,g.total,tag7(cfg,d)]+(g.done ? means7(g.rows[d],4*measured.size()) : [])) }
    }
    List notes=[['项目','统计口径']]
    cfg.plan.each { ch ->
        notes.add([tag7(cfg,ch.id),[ch.draw?'圈细胞':null,ch.measure?'测细胞强度':null,ch.bg?'画三个背景':null].findAll{it}.join('  ·  ') ?: '未选'])
    }
    notes.addAll([
        ['定量','最大投影用于圈画。将同一轮廓应用到所有原始 Z 层，逐层计算像素均值。显示亮度与伪彩不影响结果。'],
        ['最亮 Z','各测量通道分别取原始均值最高的层，再扣除该层的本通道背景。相等取靠前层，层号从 1 起。'],
        ['参考 Z','轮廓来源通道的最亮层。参考层列让所有测量通道在这个相同的 Z 层比较。'],
        ['背景','每图每个背景通道各 3 圈。各层单独取三圈均值的算术平均，校正保留负值。未选背景时校正列留空。'],
        ['按鼠统计','各轮廓来源单独汇总，每颗细胞等权。同一细胞可能在不同来源被圈到，请勿将不同来源的数量相加。'],
        ['解释','通道间共用二维轮廓不等于同一细胞共标。逐层强度保留未校正峰值和原始像素总和。'],
        ['缺失','未保存的图不参与计算。已保存且细胞数为零，表示已确认该来源无细胞。背景单独测量时见背景明细。']])
    Map sheets=drawn ? ['单细胞':cells,'每张图':images,'每只鼠':mice,'逐层强度':layers] : [:]
    if(background) sheets['背景明细']=bg
    if(!drawn) sheets['图片进度']=images
    sheets['说明']=notes
    sheets
}
String column7(int n) {
    String value=''
    while(n>0) { n--; value=Character.toString((char)(65+n%26))+value;n=n.intdiv(26) }
    value
}
void export7(List files,Map all,Map cfg) {
    File target=new File(cfg.out,'Intensity.xlsx')
    def tables=tables7(files,all,cfg)
    while(true) {
        try {
            atomicWrite(target){tmp->bookPV(tmp,tables)}
            return
        } catch(IOException e) {
            if(!IJ.showMessageWithCancel('不能更新统计表','请关闭 Intensity.xlsx 后确定重试。ROI 已保存，取消后也可重建统计表。\n'+e.message))
                throw new IOException('请在启动时选择“仅重建本批次统计表”。')
        }
    }
}


@groovy.transform.CompileStatic
class FluorCanvas extends JPanel {
    final int iw, ih
    final boolean hold
    final java.awt.image.BufferedImage sourceRGB
    private java.awt.image.BufferedImage layer
    private boolean dirty=true
    private int lastW=0,lastH=0
    double scale=1d, dx=0d, dy=0d
    int percent=10
    boolean readyForTrace=true,polygonMode=false
    int channel=3
    JLabel zoomText
    Closure onROI
    Closure onCancel
    List<Roi> outlines=new ArrayList<Roi>()
    private final java.awt.Polygon trail=new java.awt.Polygon()
    private final java.awt.geom.Path2D.Double path=new java.awt.geom.Path2D.Double()
    private boolean pan=false
    private int panX,panY

    FluorCanvas(int w,int h,boolean hold) {
        super(true)
        this.iw=w
        this.ih=h
        this.hold=hold
        sourceRGB=new java.awt.image.BufferedImage(w,h,java.awt.image.BufferedImage.TYPE_INT_RGB)
        setBackground(Color.BLACK)
        setOpaque(true)
        setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.CROSSHAIR_CURSOR))
        enableEvents(java.awt.AWTEvent.MOUSE_EVENT_MASK | java.awt.AWTEvent.MOUSE_MOTION_EVENT_MASK | java.awt.AWTEvent.MOUSE_WHEEL_EVENT_MASK)
    }
    void recolor(short[] data,int c,double lo,double hi,Color color) {
        channel=c
        int[] dst=((java.awt.image.DataBufferInt)sourceRGB.getRaster().getDataBuffer()).getData()
        int[] map=new int[65536]
        double gain=255d/(hi-lo)
        for(int i=0;i<65536;i++) {
            int v=(int)Math.max(0d,Math.min(255d,(i-lo)*gain))
            map[i]=((color.getRed()*v).intdiv(255)<<16) | ((color.getGreen()*v).intdiv(255)<<8) | (color.getBlue()*v).intdiv(255)
        }
        for(int i=0;i<dst.length;i++) dst[i]=map[data[i]&65535]
        redrawBase()
    }
    void redrawBase() {dirty=true;repaint()}
    void overlay(List<Roi> items) {outlines=items;redrawBase()}
    private double fit() { Math.min(getWidth()/(double)iw,getHeight()/(double)ih) }
    void overview() {
        if (getWidth()<=0 || getHeight()<=0) return
        lastW=getWidth()
        lastH=getHeight()
        scale=fit()
        dx=(lastW-iw*scale)*0.5d
        dy=(lastH-ih*scale)*0.5d
        changed()
    }
    private double bound(double offset,double spare) {
        Math.max(Math.min(0d,spare),Math.min(Math.max(0d,spare),offset))
    }
    private void changed() {
        dx=bound(dx,getWidth()-iw*scale)
        dy=bound(dy,getHeight()-ih*scale)
        if (zoomText!=null) zoomText.setText(String.format(Locale.ROOT,'%.1f%%',scale*100d))
        redrawBase()
    }
    @Override protected void processMouseWheelEvent(java.awt.event.MouseWheelEvent e) {
        e.consume()
        if (getWidth()<1 || getHeight()<1) return
        if (lastW!=getWidth() || lastH!=getHeight()) overview()
        double next=Math.min(32d,scale*Math.pow(1d+percent/100d,-e.getPreciseWheelRotation()))
        if (next<=fit()*(1d+1e-9d)) {overview();return}
        int x=e.getX(),y=e.getY()
        dx=x-(x-dx)*next/scale
        dy=y-(y-dy)*next/scale
        scale=next
        changed()
    }
    int screenX(int x) { (int)Math.round(dx+x*scale) }
    int screenY(int y) { (int)Math.round(dy+y*scale) }
    boolean active() {trail.npoints>0}
    void cancel() {
        trail.reset()
        path.reset()
        repaint()
        if (onCancel!=null) onCancel.call()
    }
    private void point(MouseEvent e) {
        double xx=(e.getX()-dx)/scale, yy=(e.getY()-dy)/scale
        if (xx<0d || yy<0d || xx>iw || yy>ih) return
        int x=(int)Math.round(xx),y=(int)Math.round(yy)
        int n=trail.npoints
        if (n>0 && x==trail.xpoints[n-1] && y==trail.ypoints[n-1]) return
        trail.addPoint(x,y)
        if (n==0) {path.moveTo(x,y);repaint()}
        else {
            path.lineTo(x,y)
            int a=screenX(trail.xpoints[n-1]), b=screenY(trail.ypoints[n-1])
            int c=screenX(x),d=screenY(y)
            repaint(Math.min(a,c)-8,Math.min(b,d)-8,Math.abs(a-c)+17,Math.abs(b-d)+17)
        }
    }
    private void closePath() {
        if (trail.npoints<3 || trail.getBounds().width<1 || trail.getBounds().height<1) {
            if (hold) cancel()
            return
        }
        Roi r=new PolygonRoi(trail.xpoints,trail.ypoints,trail.npoints,polygonMode ? Roi.POLYGON : Roi.FREEROI)
        trail.reset()
        path.reset()
        repaint()
        if (onROI!=null) onROI.call(r)
    }
    @Override protected void processMouseEvent(MouseEvent e) {
        if (e.getID()==MouseEvent.MOUSE_PRESSED) {
            if (SwingUtilities.isRightMouseButton(e)) {cancel();return}
            if (SwingUtilities.isMiddleMouseButton(e) || e.isShiftDown()) {
                pan=true
                panX=e.getX()
                panY=e.getY()
                return
            }
            if (!readyForTrace || !SwingUtilities.isLeftMouseButton(e)) return
            boolean ongoing=active()
            point(e)
            if (ongoing && !hold && (!polygonMode || e.getClickCount()>=2)) closePath()
        } else if (e.getID()==MouseEvent.MOUSE_RELEASED) {
            if (pan) {pan=false;return}
            if (hold && active() && SwingUtilities.isLeftMouseButton(e)) {point(e);closePath()}
        }
    }
    @Override protected void processMouseMotionEvent(MouseEvent e) {
        if (pan && e.getID()==MouseEvent.MOUSE_DRAGGED) {
            dx+=e.getX()-panX
            dy+=e.getY()-panY
            panX=e.getX()
            panY=e.getY()
            changed()
        } else if (!polygonMode && active() && (!hold || e.getID()==MouseEvent.MOUSE_DRAGGED)) point(e)
    }
    private void makeBase(int w,int h) {
        if (layer==null || layer.getWidth()!=w || layer.getHeight()!=h)
            layer=new java.awt.image.BufferedImage(w,h,java.awt.image.BufferedImage.TYPE_INT_RGB)
        java.awt.Graphics2D p=layer.createGraphics()
        try {
            p.setColor(Color.BLACK)
            p.fillRect(0,0,w,h)
            def transform=new java.awt.geom.AffineTransform(scale,0d,0d,scale,dx,dy)
            p.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,java.awt.RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR)
            p.drawImage(sourceRGB,transform,null)
            p.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING,java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
            p.setStroke(new java.awt.BasicStroke(1.1f))
            p.setFont(new java.awt.Font('SansSerif',java.awt.Font.BOLD,12))
            for (Roi r:outlines) {
                java.awt.Polygon polygon=r.getPolygon()
                if (polygon==null || polygon.npoints==0) continue
                Color col=r.getStrokeColor()
                p.setColor(col==null ? Color.CYAN : col)
                p.draw(transform.createTransformedShape(polygon))
                String name=r.getName()
                if (name!=null) {
                    int x=screenX(polygon.xpoints[0]),y=screenY(polygon.ypoints[0])-4
                    p.setColor(Color.BLACK)
                    p.drawString(name,x+1,y+1)
                    p.setColor(Color.WHITE)
                    p.drawString(name,x,y)
                }
            }
        } finally { p.dispose() }
        dirty=false
    }
    @Override protected void paintComponent(java.awt.Graphics g) {
        int w=getWidth(),h=getHeight()
        if (w<=0 || h<=0) return
        if (lastW!=w || lastH!=h) overview()
        if (dirty || layer==null) makeBase(w,h)
        g.drawImage(layer,0,0,null)
        if (!active()) return
        java.awt.Graphics2D p=(java.awt.Graphics2D)g.create()
        try {
            p.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING,java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
            p.translate(dx,dy)
            p.scale(scale,scale)
            p.setStroke(new java.awt.BasicStroke((float)(3.0d/scale),1,1))
            p.setColor(Color.BLACK)
            p.draw(path)
            p.setStroke(new java.awt.BasicStroke((float)(1.55d/scale),1,1))
            p.setColor(Color.YELLOW)
            p.draw(path)
            double rad=2.5d/scale
            p.fill(new java.awt.geom.Ellipse2D.Double(trail.xpoints[0]-rad,trail.ypoints[0]-rad,rad*2d,rad*2d))
        } finally {p.dispose()}
    }
}



List zoomSteps7() { [2,5,10,15,20,25,30,40,50,75,100] }

Map intensityView7(Map raw,Map prior,Map cfg,int index,int total) {
    def queue=new LinkedBlockingQueue<Map>()
    Map ui=[:]
    SwingUtilities.invokeAndWait {
        def canvas=new FluorCanvas(raw.w,raw.h,cfg.hold as boolean)
        canvas.name='fluorCanvas'
        def win=new JFrame(raw.title)
        win.defaultCloseOperation=WindowConstants.DO_NOTHING_ON_CLOSE
        win.background=Color.BLACK
        win.contentPane=canvas
        def dlg=new JDialog(win,'荧光强度  '+(index+1)+' / '+total+'    '+raw.title,false)
        dlg.defaultCloseOperation=WindowConstants.DO_NOTHING_ON_CLOSE
        def panel=new JPanel()
        panel.layout=new BoxLayout(panel,BoxLayout.Y_AXIS)
        def bar={ Object... elements ->
            def line=new JPanel(new FlowLayout(FlowLayout.LEFT,5,2))
            elements.each { line.add(it instanceof String ? new JLabel(it) : it) }
            panel.add(line)
        }
        List draws=channelsFor(cfg,'draw'),bgs=channelsFor(cfg,'bg'),schedule=queue7(cfg)
        Map cells=prior.cells
        List bg=prior.bg
        boolean changed=false
        boolean collecting=!draws && bg.size()<schedule.size()
        int d=draws ? draws[0] : bgs[0]
        int shown=0
        def stat=new JLabel()
        def hint=new JLabel()
        def show=new JCheckBox('显示本通道细胞',true)
        def outline=new JCheckBox('参考边界',raw.refs.size()>0)
        outline.enabled=raw.refs.size()>0
        def source=new JComboBox((draws ?: bgs).collect{tag7(cfg,it)} as String[])
        source.name='source'
        def startBg=new JButton('画背景')
        def undoBg=new JButton('撤销上一圈背景')
        def stopBg=new JButton('返回画细胞')
        def undo=new JButton('撤销上一颗')
        def choose=new JComboBox()
        def del=new JButton('删除所选')
        def low=new JTextField(6),high=new JTextField(6)
        def apply=new JButton('应用亮度')
        def fit=new JButton('显示全图')
        def zoomText=new JLabel('100.0%')
        zoomText.preferredSize=new java.awt.Dimension(86,zoomText.preferredSize.height.intValue())
        canvas.zoomText=zoomText
        def steps=zoomSteps7()
        def stepBox=new JComboBox(steps.collect{it.toString()+'%'} as String[])
        stepBox.name='wheelStep'
        int last=(int)ij.Prefs.get('roiFindMax.wheelPercent',10d)
        stepBox.selectedIndex=steps.contains(last) ? steps.indexOf(last) : 2
        canvas.percent=steps[stepBox.selectedIndex]
        stepBox.addActionListener {
            canvas.percent=steps[stepBox.selectedIndex]
            ij.Prefs.set('roiFindMax.wheelPercent',canvas.percent as double)
        }
        fit.addActionListener {canvas.overview()}
        def back=new JButton('上一张'), skip=new JButton('跳过'), exit=new JButton('退出')
        def save=new JButton('保存并下一张'), end=new JButton('保存并退出')
        back.enabled=index>0
        hint.font=hint.font.deriveFont(java.awt.Font.BOLD)
        bar(hint)
        bar(stat)
        bar(draws ? '圈细胞通道' : '查看背景',source,outline)
        if(draws) bar(show)
        bar('当前下限',low,'上限',high,apply)
        bar('滚轮步长',stepBox,zoomText,fit)
        if(draws) bar(undo,choose,del)
        if(bgs) {
            if(draws) bar(startBg,undoBg,stopBg)
            else bar(startBg,undoBg)
        }
        bar(cfg.hold ? '按住左键描边，松开闭合。右键取消。' : '单击开始，再单击闭合。右键取消。')
        bar('滚轮缩放，中键或 Shift + 拖动平移。')
        bar(back,skip,exit)
        bar(save,end)
        def channel={ collecting ? schedule[bg.size()] : d }
        def switchImage={ boolean force ->
            int c=channel()
            if (force || c!=shown) {
                Map ch=cfg.plan[c-1]
                low.text=ch.lo.toString()
                high.text=ch.hi.toString()
                canvas.recolor(raw.preview[c],c,ch.lo as double,ch.hi as double,channelPalette()[ch.color])
                shown=c
                win.title=tag7(cfg,c)+'   ·   '+raw.title
            }
        }
        def paint={
            List all=[]
            if (outline.selected) raw.refs.values().each { r->
                r.setStrokeColor(new Color(165,145,255))
                all.add(r)
            }
            int c=channel()
            if(show.selected && cells[c]) cells[c].eachWithIndex { r,i ->
                r.setName(roi7(cfg,c,i+1))
                r.setStrokeColor(Color.CYAN)
                all.add(r)
            }
            bg.eachWithIndex { r,i ->
                r.setName(roi7(cfg,schedule[i],i%3+1,true))
                r.setStrokeColor(Color.ORANGE)
                if (schedule[i]==c) all.add(r)
            }
            canvas.overlay(all)
        }
        def refresh={
            switchImage(false)
            choose.removeAllItems()
            int count=cells[d]?.size() ?: 0
            for(int i=1;i<=count;i++) choose.addItem(roi7(cfg,d,i))
            choose.selectedIndex=count-1
            undo.enabled=del.enabled=choose.enabled=!collecting && count>0
            source.enabled=!collecting && source.itemCount>1
            startBg.enabled=!collecting
            startBg.text=bg.size()==schedule.size() ? '重画背景' : (bg ? '继续画背景' : '画背景')
            stopBg.enabled=collecting
            undoBg.enabled=!bg.isEmpty()
            canvas.readyForTrace=collecting || !draws.isEmpty()
            hint.text=tag7(cfg,channel())+(collecting ? '    请画背景  '+(bg.size()%3+1)+' / 3' : (draws ? '    请圈画细胞' : '    背景已完成'))
            stat.text=draws.collect { c -> 'C'+c+' '+cells[c].size()+' 颗' }.join('   ')+(bgs ? '    背景 '+bg.size()+' / '+schedule.size() : '')+(changed ? '  *' : '')
            paint()
            dlg.pack()
        }
        def available={
            if (!canvas.active()) return true
            JOptionPane.showMessageDialog(dlg,'请先闭合正在画的轮廓，或右键取消。')
            false
        }
        source.addActionListener {
            def choices=draws ?: bgs
            int next=choices[source.selectedIndex]
            if(next==d) return
            if(!available()){source.selectedIndex=choices.indexOf(d);return}
            d=next
            refresh()
        }
        show.addActionListener {paint()}
        outline.addActionListener {paint()}
        startBg.addActionListener {
            if (!available()) return
            if (bg.size()==schedule.size()) {
                if (JOptionPane.showConfirmDialog(dlg,'重画全部 '+schedule.size()+' 个背景圈？','重画背景',
                        JOptionPane.YES_NO_OPTION)!=JOptionPane.YES_OPTION) return
                bg.clear()
                changed=true
            }
            collecting=true
            refresh()
        }
        stopBg.addActionListener { if (available()) { collecting=false;refresh() } }
        undoBg.addActionListener {
            if (!available() || !bg) return
            bg.remove(bg.size()-1)
            changed=true
            collecting=true
            refresh()
        }
        def erase={ int at ->
            if (at<0 || at>=cells[d].size() || !available()) return
            cells[d].remove(at)
            changed=true
            refresh()
        }
        undo.addActionListener{erase(cells[d].size()-1)}
        del.addActionListener{erase(choose.selectedIndex)}
        def brightness={
            try {
                double lo=Double.parseDouble(low.text.trim()),hi=Double.parseDouble(high.text.trim())
                if (!(0<=lo && hi>lo && hi<=65535)) throw new NumberFormatException()
                cfg.plan[shown-1].lo=lo
                cfg.plan[shown-1].hi=hi
                switchImage(true)
            } catch(NumberFormatException e) { JOptionPane.showMessageDialog(dlg,'亮度上下限需满足 0 ≤ 下限 < 上限 ≤ 65535。') }
        }
        [low,high,apply].each { ctrl ->ctrl.addActionListener {brightness()} }
        canvas.onROI={ Roi r ->
            try {
                stats7(r,raw.w,raw.h,raw.planes[channel()][0])
                if (collecting) {
                    bg.add(r)
                    if (bg.size()==schedule.size()) collecting=false
                } else if(draws) cells[d].add(r)
                changed=true
                refresh()
            } catch(Exception e) { JOptionPane.showMessageDialog(dlg,e.message) }
        }
        def finish={ String action ->
            if (ui.closed) return
            boolean keep=action in ['save','end']
            if (keep && !available()) return
            if (keep && bg.size()!=schedule.size() && (!draws || bg || cells.values().any{it})) {
                JOptionPane.showMessageDialog(dlg,'请完成各勾选通道的 3 个背景圈。')
                return
            }
            if (!keep && (canvas.active() || changed) && JOptionPane.showConfirmDialog(dlg,
               '放弃本图未保存的修改？已保存的记录仍保留。','确认',JOptionPane.YES_NO_OPTION)!=JOptionPane.YES_OPTION) return
            def empty=draws.findAll { c -> !cells[c] }
            if (keep && empty && JOptionPane.showConfirmDialog(dlg,
               empty.collect{tag7(cfg,it)}.join('、')+' 将记为已检查、0 颗细胞。确认保存？','确认零细胞',JOptionPane.YES_NO_OPTION)!=JOptionPane.YES_OPTION) return
            ui.closed=true
            queue.offer([action:action,cells:cells,bg:bg])
        }
        back.addActionListener{finish('back')}
        skip.addActionListener{finish('skip')}
        exit.addActionListener{finish('exit')}
        save.addActionListener{finish('save')}
        end.addActionListener{finish('end')}
        [dlg,win].each { w ->
            w.addWindowListener(new WindowAdapter(){
                @Override void windowClosing(WindowEvent e) {finish('exit')}
            })
        }
        dlg.contentPane=panel
        refresh()
        ui.place=new RoiPanelLocation('pvIntensity')
        win.setBounds(RoiPanelLocation.usable(win.graphicsConfiguration))
        win.visible=true
        canvas.overview()
        ui.place.attach(dlg,win.graphicsConfiguration)
        dlg.visible=true
        ui.dlg=dlg
        ui.win=win
    }
    try { return queue.take() }
    finally {
        SwingUtilities.invokeAndWait {
            ui.closed=true
            ui.place.remember(ui.dlg)
            ui.dlg.dispose()
            ui.win.dispose()
        }
    }
}
void runIntensity7(File root,List files,Map cfg) {
    File out=cfg.out
    if(!out.isDirectory() && !out.mkdirs()) throw new IOException('无法创建 '+out)
    new RandomAccessFile(new File(out,'session.lock'),'rw').withCloseable { lockFile ->
        def lock=lockFile.channel.tryLock()
        if(lock==null) throw new IOException('该批次正在使用中。')
        try {
            Map all=[:]
            int i=cfg.index
            for(File src:files) {
                File zip=intZip(out,src)
                if(zip.isFile()) all[src.name]=readRecord7(zip,src,cfg)
                else if(cfg.legacy) {
                    File old=new File(cfg.legacy,src.name+'_PV_ROIs.zip')
                    if(old.isFile()) {
                        IJ.showStatus('读取 V2 轮廓  '+src.name)
                        readRecord7(old,src,cfg,true)
                        def state=restore7(old,cfg,true)
                        def raw=openIntensity(src,cfg)
                        all[src.name]=save7(zip,src,cfg,raw,state.cells,state.bg)
                    }
                }
            }
            if(cfg.legacy) checkpoint7(out,cfg,files[i].name)
            if(cfg.onlyTable || cfg.legacy) export7(files,all,cfg)
            if(cfg.onlyTable) return
            while(i>=0 && i<files.size()) {
                File src=files[i]
                checkpoint7(out,cfg,src.name)
                File zip=intZip(out,src)
                def prior=restore7(zip,cfg)
                def raw=openIntensity(src,cfg)
                def reply=intensityView7(raw,prior,cfg,i,files.size())
                if(reply.action=='exit') {checkpoint7(out,cfg,src.name);break}
                if(reply.action=='back') { i--;continue }
                if(reply.action in ['save','end']) {
                    all[src.name]=save7(zip,src,cfg,raw,reply.cells,reply.bg)
                    IJ.log('已保存  '+zip.name)
                    export7(files,all,cfg)
                }
                i++
                checkpoint7(out,cfg,i<files.size()?files[i].name:null)
                if(reply.action=='end') break
            }
        } finally {lock.release()}
    }
}
void intensity7() {
    File root=folderPrompt('选择荧光图像文件夹')
    if(!root) return
    def files=(root.listFiles() ?: []).findAll { it.file && it.name==~/(?i).+\.(tiff?|nd2)/ }
        .sort { it.name.toLowerCase(Locale.ROOT).replaceAll(/\d+/) { String n -> n.padLeft(16,'0') } }
    if(!files) throw new IOException('未找到 TIFF 或 ND2 文件。')
    Map cfg=intensityOptions(root,files)
    if(!cfg) return
    runIntensity7(root,files,cfg)
    IJ.showMessage('荧光强度','结果目录\n'+cfg.out.absolutePath)
}


List identityPV(String filename) {
    def match=filename =~ /(?i)^(.+)-(\d+)-(\d+)-([LR])\.tiff?$/
    match.matches() ? [match.group(1),match.group(1)+'-'+match.group(2),match.group(3),match.group(4).toUpperCase(Locale.ROOT)] :
        ['',filename,'','']
}
String quotePV(Object s) { s.toString().replace('&','&amp;').replace('<','&lt;').replace('>','&gt;').replace('"','&quot;') }

void bookPV(File dest,Map tables) {
    String ns='http://schemas.openxmlformats.org/spreadsheetml/2006/main'
    String rel='http://schemas.openxmlformats.org/officeDocument/2006/relationships'
    String rtag='<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
    String mime='application/vnd.openxmlformats-officedocument.spreadsheetml.'
    String types='<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="'+mime+'sheet.main+xml"/><Override PartName="/xl/styles.xml" ContentType="'+mime+'styles+xml"/>'
    String wb='<workbook xmlns="'+ns+'" xmlns:r="'+rel+'"><sheets>'
    String relationships=rtag+'<Relationship Id="rStyle" Type="'+rel+'/styles" Target="styles.xml"/>'
    String styles='<styleSheet xmlns="'+ns+'">'+'''
    <fonts count="2"><font><sz val="11"/><name val="Calibri"/></font><font><b/><color rgb="FFFFFFFF"/><sz val="11"/><name val="Calibri"/></font></fonts>
    <fills count="3"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill><fill><patternFill patternType="solid"><fgColor rgb="FF165466"/><bgColor indexed="64"/></patternFill></fill></fills>
    <borders count="1"><border/></borders>
    <cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
    <cellXfs count="3"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/><xf numFmtId="0" fontId="1" fillId="2" borderId="0" xfId="0" applyFill="1" applyFont="1"/><xf numFmtId="2" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/></cellXfs>
    <cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles></styleSheet>'''
    dest.withOutputStream { stream ->
        new ZipOutputStream(new BufferedOutputStream(stream)).withCloseable { zip ->
            def put={ String name,String xml ->
                zip.putNextEntry(new ZipEntry(name))
                zip.write(xml.getBytes('UTF-8'))
                zip.closeEntry()
            }
            put('_rels/.rels',rtag+'<Relationship Id="rId1" Type="'+rel+'/officeDocument" Target="xl/workbook.xml"/></Relationships>')
            put('xl/styles.xml',styles)
            int id=0
            tables.each { name,rows ->
                id++
                String part='worksheets/sheet'+id+'.xml'
                types+='<Override PartName="/xl/'+part+'" ContentType="'+mime+'worksheet+xml"/>'
                wb+='<sheet name="'+quotePV(name)+'" sheetId="'+id+'" r:id="rId'+id+'"/>'
                relationships+='<Relationship Id="rId'+id+'" Type="'+rel+'/worksheet" Target="'+part+'"/>'
                int cols=rows[0].size()
                List letters=(1..cols).collect { n -> column7(n) }
                String range='A1:'+letters[cols-1]+rows.size()
                StringBuilder xml=new StringBuilder('<worksheet xmlns="'+ns+'"><dimension ref="'+range+'"/><sheetViews><sheetView workbookViewId="0"><pane ySplit="1" topLeftCell="A2" activePane="bottomLeft" state="frozen"/></sheetView></sheetViews><cols>')
                rows[0].eachWithIndex { title,k ->
                    int width=title=='图片' ? 28 : title=='ROI 文件' ? 42 : title=='统计口径' ? 118 : (k<4 && name!='说明' ? 14 : Math.min(60,Math.max(21,title.size()*2+2)))
                    xml.append('<col min="'+(k+1)+'" max="'+(k+1)+'" width="'+width+'" customWidth="1"/>')
                }
                xml.append('</cols><sheetData>')
                rows.eachWithIndex { row,r ->
                    xml.append('<row r="'+(r+1)+'"'+(r ? '' : ' ht="24" customHeight="1"')+'>')
                    row.eachWithIndex { value,c ->
                        if (value!=null) {
                            xml.append('<c r="'+letters[c]+(r+1)+'"')
                            if (value instanceof Number) {
                                boolean decimal=value instanceof Double || value instanceof BigDecimal || value instanceof Float
                                xml.append(decimal ? ' s="2"><v>' : '><v>').append(value.toString()).append('</v></c>')
                            } else xml.append(r==0 ? ' s="1"' : '').append(' t="inlineStr"><is><t>').append(quotePV(value)).append('</t></is></c>')
                        }
                    }
                    xml.append('</row>')
                }
                xml.append('</sheetData>')
                if (name!='说明') xml.append('<autoFilter ref="'+range+'"/>')
                put('xl/'+part,xml.append('</worksheet>').toString())
            }
            put('xl/workbook.xml',wb+'</sheets></workbook>')
            put('xl/_rels/workbook.xml.rels',relationships+'</Relationships>')
            put('[Content_Types].xml',types+'</Types>')
        }
    }
}
