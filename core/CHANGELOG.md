### Core Core-ktx {version} {:#core-{version}}

{{date}}

`androidx.test:core:{version}` and `androidx.test:core-ktx:{version}` are released.

**Bug Fixes**

* Skip the `EmptyActivity` launch workaround in
  `InstrumentationActivityInvoker#finishActivity` on API 30+.
* Unregister the API 29+ `ViewTreeObserver` frame-commit callback in
  `ViewCapture#forceRedraw` when the coroutine completes or is canceled.

**New Features**

**Breaking Changes**

**API Changes**

**Breaking API Changes**

**Known Issues**
