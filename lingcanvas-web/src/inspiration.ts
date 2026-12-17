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
]

export function referenceApp(item: Reference) {
  return item.category === '商品' ? '102' : '101'
}

export function referenceImage(item: Reference) {
  return `/inspiration/${item.id}.jpg`
}
