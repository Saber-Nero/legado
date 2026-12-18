import { HdsTabs, hdsMaterial } from '@kit.UIDesignKit';
import { deviceInfo } from '@kit.BasicServicesKit';
import { UIContext } from '@ohos.arkui.UIContext';
import { scanBarcode, scanCore } from '@kit.ScanKit';
import { BusinessError } from '@kit.BasicServicesKit';
import legado from 'liblegado_napi.so';

interface Item {
  id: string
  title: string
}

interface Tab extends Item {
  selected: boolean
  label: boolean
}

interface ShelfBook extends Item {
  author: string
  chapter: string
  cover: string
}

class MainState {
  accent: string = '#2865ED';
  text: string = '#333333';
  size: number = 24;
  height: number = 56;
  safeBottom: number = 0;
  inset: number = 0;
  bar: string = '#F7F7F7';
  tabs: Tab[] = [];
  groups: Item[] = [];
  books: ShelfBook[] = [];
  group: string = '';
  top: number = 0;
  refreshing: boolean = false;
}

async function scanSource(ui: UIContext): Promise<void> {
  let value = '';
  try {
    const context = ui.getHostContext();
    if (context) {
      const result = await scanBarcode.startScanForResult(context, {
        scanTypes: [scanCore.ScanType.QR_CODE], enableAlbum: true
      });
      value = result.originalValue;
    }
  } catch (error) {
    if ((error as BusinessError).code !== 1000500002) {
      ui.getPromptAction().showToast({ message: '无法识别二维码，请重试' });
    }
  } finally {
    legado.mainUiEvent('scan:' + value);
  }
}

export function receiveMainUi(value: string, ui: UIContext): void {
  if (value === 'scan') {
    scanSource(ui);
    return;
  }
  const state = JSON.parse(value) as MainState;
  AppStorage.setOrCreate<MainState>(state.tabs ? 'legadoNav' : 'legadoBooks', state);
}

function icon(title: string): Resource {
  switch (title) {
    case '首页': return $r('sys.symbol.house');
    case '书架': return $r('sys.symbol.book');
    case '发现': return $r('sys.symbol.compass');
    default: return $r('sys.symbol.person');
  }
}

@Component
struct TabStrip {
  @StorageProp('legadoNav') model: MainState = new MainState();

  private maskRgb(): string {
    if (this.model.bar.startsWith('#00')) {
      return this.model.text.endsWith('ffffff') ? '161616' : 'f1f3f5';
    }
    return this.model.bar.slice(-6);
  }

  private selectedIndex(): number {
    return Math.max(0, this.model.tabs.findIndex((tab: Tab) => tab.selected));
  }

  private select(index: number): void {
    const tab = this.model.tabs[index];
    if (tab) legado.mainUiEvent('tab:' + tab.id);
  }

  @Builder
  tabIcon(index: number) {
    Column({ space: 2 }) {
      SymbolGlyph(icon(this.model.tabs[index].title))
        .fontSize(this.model.size)
        .fontColor([this.model.tabs[index].selected ? this.model.accent : this.model.text])
        .fontWeight(this.model.tabs[index].selected ? FontWeight.Bold : FontWeight.Regular)
      if (this.model.tabs[index].label) {
        Text(this.model.tabs[index].title).fontSize(11)
          .fontColor(this.model.tabs[index].selected ? this.model.accent : this.model.text)
      }
    }
    .width('100%').height('100%').justifyContent(FlexAlign.Center)
    .accessibilityText(this.model.tabs[index].title).accessibilityGroup(true)
  }

  build() {
    if (this.model.tabs.length > 0) {
      if (deviceInfo.sdkApiVersion >= 23 && canIUse('SystemCapability.UIDesign.HDSComponent.Core')) {
        // 内容由下层 Compose Pager 持有，HDS 只负责悬浮页签，避免维护两套页面栈。
        Stack({ alignContent: Alignment.Bottom }) {
          // 仅手势区完全遮住滚动文字，向上渐隐，不影响胶囊采样下方内容。
          if (this.model.safeBottom > 0) {
            Row().width('100%').height(this.model.safeBottom + 10)
              .linearGradient({
                direction: GradientDirection.Bottom,
                colors: [
                  ['#00' + this.maskRgb(), 0],
                  ['#ff' + this.maskRgb(), 10 / (this.model.safeBottom + 10)],
                  ['#ff' + this.maskRgb(), 1]
                ]
              })
              .hitTestBehavior(HitTestMode.None)
          }
          HdsTabs({ index: this.selectedIndex() }) {
            ForEach(this.model.tabs, (tab: Tab, index: number) => {
              TabContent() {
                Row().hitTestBehavior(HitTestMode.None)
              }.tabBar(this.tabIcon(index))
            }, (tab: Tab, index: number) => tab.id + ':' + index)
          }
          .width('100%').height('100%')
          .scrollable(false).vertical(false).barOverlap(true)
          .barPosition(BarPosition.End).barHeight(this.model.height)
          .barFloatingStyle({
            barBottomMargin: this.model.safeBottom + 10,
            gradientMask: { maskHeight: this.model.height + this.model.safeBottom + 24 },
            barSideMargin: 18,
            systemMaterialEffect: {
              materialType: hdsMaterial.MaterialType.IMMERSIVE,
              materialLevel: hdsMaterial.MaterialLevel.ADAPTIVE
            }
          })
          .onTabBarClick((index: number) => this.select(index))
        }.width('100%').height('100%')
      } else {
        Row() {
          ForEach(this.model.tabs, (tab: Tab, index: number) => {
            Stack() {
              this.tabIcon(index)
            }.layoutWeight(1).height('100%').onClick(() => this.select(index))
          }, (tab: Tab, index: number) => tab.id + ':' + index)
        }.width('100%').height(this.model.height + this.model.safeBottom)
        .padding({ bottom: this.model.safeBottom }).backgroundColor(this.model.bar)
      }
    }
  }
}

@Component
struct GroupStrip {
  @StorageProp('legadoBooks') model: MainState = new MainState();

  build() {
    List({ space: 18 }) {
      ForEach(this.model.groups, (group: Item) => {
        ListItem() {
          Column({ space: 5 }) {
            Text(group.title).fontSize(16).maxLines(1)
              .fontColor(group.id === this.model.group ? this.model.accent : this.model.text)
              .fontWeight(group.id === this.model.group ? FontWeight.Bold : FontWeight.Regular)
            Row().height(3).width(22).borderRadius(2)
              .backgroundColor(group.id === this.model.group ? this.model.accent : Color.Transparent)
          }.justifyContent(FlexAlign.Center).height('100%').padding({ top: 7 })
          .gesture(GestureGroup(GestureMode.Exclusive,
            LongPressGesture().onAction(() => legado.mainUiEvent('edit:' + group.id)),
            TapGesture().onAction(() => legado.mainUiEvent('group:' + group.id))
          ))
        }
      }, (group: Item) => JSON.stringify(group) + this.model.group + this.model.accent + this.model.text)
    }.listDirection(Axis.Horizontal).scrollBar(BarState.Off)
    .width('100%').height('100%').padding({ left: 18, right: 8 })
  }
}

// 大书架只创建可见行。数据来自共享层快照，原生端不直接访问数据库。
class ShelfData implements IDataSource {
  private items: ShelfBook[] = [];
  private listeners: DataChangeListener[] = [];

  totalCount(): number { return this.items.length; }
  getData(index: number): ShelfBook { return this.items[index]; }

  registerDataChangeListener(listener: DataChangeListener): void {
    this.listeners.push(listener);
  }

  unregisterDataChangeListener(listener: DataChangeListener): void {
    const index = this.listeners.indexOf(listener);
    if (index >= 0) this.listeners.splice(index, 1);
  }

  update(items: ShelfBook[]): void {
    this.items = items;
    this.listeners.forEach((listener: DataChangeListener) => listener.onDataReloaded());
  }
}

@Component
struct ShelfList {
  private source: ShelfData = new ShelfData();

  aboutToAppear(): void {
    this.source.update(this.model.books);
  }
  @StorageProp('legadoBooks') @Watch('changed') model: MainState = new MainState();
  private scroller: Scroller = new Scroller();
  private lastTop: number = 0;
  private lastGroup: string = '';

  changed(): void {
    this.source.update(this.model.books);
    if (this.lastTop !== this.model.top || this.lastGroup !== this.model.group) {
      this.scroller.scrollEdge(Edge.Top);
      this.lastTop = this.model.top;
      this.lastGroup = this.model.group;
    }
  }

  @Builder
  bookRow(book: ShelfBook) {
    Row({ space: 14 }) {
      Stack() {
        Text(book.title).fontSize(13).fontWeight(FontWeight.Medium).fontColor('#435782')
          .maxLines(4).textOverflow({ overflow: TextOverflow.Ellipsis }).padding(7)
        if (book.cover) {
          Image(book.cover).objectFit(ImageFit.Cover).width('100%').height('100%')
        }
      }.width(62).height(84).backgroundColor('#E4EAF7').borderRadius(6).clip(true)
      Column({ space: 6 }) {
        Text(book.title).fontSize(17).fontWeight(FontWeight.Medium).fontColor(this.model.text)
          .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        Text(book.author).fontSize(13).fontColor(this.model.text).opacity(0.65).maxLines(1)
        Text(book.chapter || '未读').fontSize(13).fontColor(this.model.text).opacity(0.6)
          .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
      }.alignItems(HorizontalAlign.Start).layoutWeight(1)
    }.width('100%').padding({ left: 18, right: 18, top: 10, bottom: 10 })
    .gesture(GestureGroup(GestureMode.Exclusive,
      LongPressGesture().onAction(() => legado.mainUiEvent('info:' + book.id)),
      TapGesture().onAction(() => legado.mainUiEvent('open:' + book.id))
    ))
  }

  build() {
    if (this.model.books.length === 0) {
      Column({ space: 12 }) {
        SymbolGlyph($r('sys.symbol.book')).fontSize(42).fontColor([this.model.accent])
        Text('书架还是空的').fontSize(17).fontWeight(FontWeight.Medium).fontColor(this.model.text)
        Text('搜索书籍或从发现页添加').fontSize(14).fontColor(this.model.text).opacity(0.6)
      }.width('100%').height('100%').justifyContent(FlexAlign.Center)
    } else {
      Refresh({ refreshing: this.model.refreshing }) {
        List({ scroller: this.scroller }) {
          LazyForEach(this.source, (book: ShelfBook) => {
            ListItem() {
              this.bookRow(book)
            }
          }, (book: ShelfBook) => JSON.stringify(book) + this.model.text)
        }.width('100%').height('100%').contentEndOffset(this.model.inset)
      }.onRefreshing(() => legado.mainUiEvent('refresh'))
    }
  }
}

@Builder
export function NativeTabs(param: object) {
  TabStrip()
}

@Builder
export function NativeGroups(param: object) {
  GroupStrip()
}

@Builder
export function NativeShelf(param: object) {
  ShelfList()
}
