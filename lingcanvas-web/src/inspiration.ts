export const categories = ['全部', '风光', '商品', '艺术', '动物', '建筑'] as const
export type Category = typeof categories[number]

export interface Reference {
  id: string
  title: string
  category: Exclude<Category, '全部'>
  prompt: string
}

export const references: Reference[] = [
  { id: 'starlight', title: '银河以南', category: '风光', prompt: '雪山的轮廓沉入靛蓝夜色，银河像粉紫色薄雾横过山脊，一道流星斜落，长曝光风光摄影。' },
  { id: 'audio', title: '柠檬节拍', category: '商品', prompt: '一副黑色头戴耳机放在明黄背景上，俯拍，利落的弧线、柔和的投影，极简产品海报。' },
  { id: 'bouquet', title: '花开静物', category: '艺术', prompt: '朱红与象牙白的花束从深褐色背景中浮现，古典油画风格，细腻花瓣，明暗对比强烈。' },
  { id: 'boat', title: '碧湖一隅', category: '风光', prompt: '群山围绕的翡翠色湖泊，木栈桥伸向湖心，一艘小船停在浅水边，清透日光，旅行画册构图。' },
  { id: 'fox', title: '雪地来客', category: '动物', prompt: '一只橘红色狐狸站在浅蓝雪地上，耳朵竖起，远处的背景柔和虚化，突出细密毛发。' },
  { id: 'kyoto', title: '暮色古都', category: '建筑', prompt: '日暮时分的京都石板坡道，两侧木屋亮起暖黄灯光，远处的塔楼与蓝色天空构成剪影。' },
  { id: 'amber', title: '琥珀光影', category: '商品', prompt: '琥珀色滴管瓶置于沙色台面，棕榈叶影从左上方斜落，暖调自然光，保留玻璃折射细节。' },
  { id: 'pigment', title: '浮色', category: '艺术', prompt: '深蓝背景中洋红、青蓝和橘色颜料在水中扩散，细丝翻卷，定格流动的瞬间，抽象微距。' },
  { id: 'poppies', title: '向阳而生', category: '风光', prompt: '从花丛低处仰看金色花朵与晴朗的蓝天，阳光透过轻薄的花瓣，边缘虚化，胶片质感。' },
  { id: 'facets', title: '白色切面', category: '建筑', prompt: '蓝灰晴空下的白色现代建筑，仰视透视，几何折面与透明玻璃立面交错，留出大片天空。' },
  { id: 'tabby', title: '午后小憩', category: '动物', prompt: '一只虎斑猫趴在柔软的沙发上，平视特写，浅色靠垫，柔和窗光照亮眼睛和胡须。' },
  { id: 'time', title: '平行时刻', category: '商品', prompt: '两只浅色腕表斜向平行摆放，浅灰底色，黑白表盘对比，俯拍构图，干净的漫射光。' },
  { id: 'neon', title: '霓虹夜行', category: '建筑', prompt: '夜晚的城市街道，远处蓝紫色霓虹沿两侧建筑延伸，湿润路面倒映灯光，电影宽银幕构图。' },
  { id: 'grove', title: '林间牧歌', category: '艺术', prompt: '金色阳光洒在树下的羊群和石屋上，远景掩映在树丛中，欧洲乡野油画，温暖柔和的笔触。' },
  { id: 'tide', title: '海面之下', category: '风光', prompt: '镜头紧贴海面，深青色波浪在前景起伏，天空呈浅粉渐变，清晨的冷光，细腻的水面纹理。' },
  { id: 'bird', title: '翠羽', category: '动物', prompt: '蓝绿色翠鸟侧身停在枝头，明黄色背景虚化，清晰羽毛纹理，自然光长焦摄影。' },
  { id: 'sneaker', title: '失重瞬间', category: '商品', prompt: '白橙运动鞋在暖灰背景中悬浮，鞋尖向下倾斜，侧面柔光刻画鞋底纹理和轮廓。' },
  { id: 'ridge', title: '日照山巅', category: '风光', prompt: '远处雪峰染上橘红色的晚霞，湖面如镜，冷青色水面与山顶暖光呼应，广角风光。' },
  { id: 'city', title: '仰望天际', category: '建筑', prompt: '从街道中心仰望两侧摩天楼，玻璃窗映出灰色天空，对称透视，黑白建筑摄影。' },
  { id: 'sparks', title: '湖畔焰火', category: '艺术', prompt: '深蓝夜空下，一簇金色和粉色烟花在湖面上方展开，倒影拉成长长的光带，节日海报。' },
  { id: 'fern', title: '蕨叶的秘密', category: '风光', prompt: '从上方观察深绿的蕨叶，叶片层层舒展，林间散射光，微距植物摄影。' },
  { id: 'refuge', title: '雾中木屋', category: '建筑', prompt: '薄雾缠绕高山，一间木屋独立在湖边，远处的云朵映在水上，低饱和青绿色，静谧清晨。' },
  { id: 'river', title: '深林倒影', category: '风光', prompt: '常青树林围绕一条安静的河流，朦胧的山峰在远处若隐若现，晨光穿过林间雾气。' },
  { id: 'highland', title: '风过高地', category: '风光', prompt: '青色高地延伸至云层下，夕阳穿过天空照在岩壁和草坡上，远近层次分明，史诗感风景。' },
  { id: 'aurora', title: '极光森林', category: '风光', prompt: '绿色极光在紫色夜空中流动，前景是高耸的针叶林剪影，仰拍星空，轻微长曝光。' },
  { id: 'acorn', title: '探头一刻', category: '动物', prompt: '小松鼠从暗处探出脑袋，橘棕色绒毛被细窄的侧光勾亮，黑色背景，正面特写。' },
  { id: 'curve', title: '天空曲线', category: '建筑', prompt: '两面蓝灰色建筑立面向内收拢，白色曲线层层交叠，仰望一小片天蓝，建筑杂志封面。' },
  { id: 'liquid', title: '熔化的紫', category: '艺术', prompt: '紫红色液态金属在暗处翻涌，银白高光沿褶皱流动，抽象材质实验，微距摄影。' },
  { id: 'instant', title: '瞬间留影', category: '商品', prompt: '白色复古拍立得摆在浅灰台面，柔光映出镜头的彩色反光，平视构图，上方留白。' },
  { id: 'shore', title: '潮汐来信', category: '风光', prompt: '粉橙色日光掠过海平线，薄薄的白浪斜向铺上细沙，清透的浅青海岸，柔焦胶片。' },
  { id: 'elephant', title: '林间巨象', category: '动物', prompt: '大象从墨绿色丛林中走出，前景一棵斜树，温暖的红褐色皮肤映衬阴影中的树叶。' },
  { id: 'portal', title: '光的入口', category: '艺术', prompt: '狭长通道尽头是一扇亮橙色光门，两侧墙壁泛起蓝紫和玫红的反光，对称空间。' },
  { id: 'sage', title: '鼠尾草绿', category: '商品', prompt: '哑光绿色随行瓶立于灰白背景前，近景裁切，柔和轮廓光，突出磨砂材质和圆润肩线。' },
  { id: 'canyon', title: '穿越赤岩', category: '风光', prompt: '空旷公路伸向红色峡谷，一条黄色中线贯穿画面，岩石色彩浓郁，公路电影质感。' },
  { id: 'skyline', title: '云端交汇', category: '建筑', prompt: '从街口向上仰望几幢深色玻璃大楼，灰蓝云层在几何窗格中反射，强烈透视。' },
  { id: 'lion', title: '草原巡游', category: '动物', prompt: '鬃毛浓密的雄狮在草地上缓步前行，侧面抓拍，虚化的灌木林和柔和逆光。' },
  { id: 'folds', title: '白纸涟漪', category: '艺术', prompt: '白色纸张叠成缓缓延展的弧面，线条疏密有序，极浅的冷灰阴影，极简浮雕。' },
  { id: 'lens', title: '暗房器材', category: '商品', prompt: '黑色相机和镜头俯拍平铺在碳灰色桌面，窄束灯光勾勒镜头刻度，低调静物。' },
  { id: 'velvet', title: '绿色波浪', category: '风光', prompt: '高空俯瞰绵延的绿色山丘，低角度阳光掠过细密植被，明暗交错，如柔软的绒面。' },
  { id: 'westminster', title: '钟楼时刻', category: '建筑', prompt: '石砌钟楼矗立在河岸，灰白的积云压低天空，远景横构图，细腻英伦建筑摄影。' },
  { id: 'forage', title: '林中午餐', category: '动物', prompt: '红松鼠坐在粗糙树干上，双手抱着松果，尾巴卷起，嫩绿色背景化成柔和光斑。' },
  { id: 'spectrum', title: '春日光谱', category: '艺术', prompt: '从珊瑚红到奶油黄再到湖蓝的柔和色带，模糊边界，浅色中心发光，抽象海报底纹。' },
  { id: 'latte', title: '午间碰杯', category: '商品', prompt: '从上方捕捉三杯咖啡相聚的瞬间，奶泡上精细的叶形拉花，暖棕色咖啡馆背景。' },
  { id: 'midnight', title: '星海孤舟', category: '风光', prompt: '一叶小舟停在镜面湖上，银河和夜空倒映在水中，地平线上微微透出橙色光芒。' },
  { id: 'studio', title: '午后工作室', category: '建筑', prompt: '黑色细框玻璃隔断沿着走廊延伸，浅色地面反射天光，暖色吊灯点缀简洁办公空间。' },
  { id: 'scraps', title: '城市碎片', category: '艺术', prompt: '撕裂的街头海报层层覆盖，黑白字块穿插薄荷绿与粉色纸片，粗糙边缘，拼贴印刷质感。' },
  { id: 'mirror', title: '蓝调湖面', category: '风光', prompt: '淡紫暮色下雪山横卧在水面尽头，薄雾穿过山腰，构图上下对称，冷色调风光摄影。' },
  { id: 'avenue', title: '金色长街', category: '建筑', prompt: '夕阳穿过城市天际线，笔直的大道在高楼之间延伸到远方，金色光束与冷灰建筑对比。' },
]

export function referenceApp(item: Reference) {
  return item.category === '商品' ? '102' : '101'
}

export function referenceImage(item: Reference) {
  return `/inspiration/${item.id}.jpg`
}
