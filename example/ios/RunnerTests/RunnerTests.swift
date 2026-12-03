import Flutter
import Octopus
import SwiftUI
import UIKit
import XCTest


@testable import octopus_sdk_flutter

// This demonstrates a simple unit test of the Swift portion of this plugin's implementation.
//
// See https://developer.apple.com/documentation/xctest for more information about using XCTest.

class RunnerTests: XCTestCase {

  @MainActor
  func testLogoutWaitsForAnExchangeAlreadyInsideTheSdk() async {
    let sdk = NSObject()
    let firstEngine = SSOSessionChanges.forSDK(sdk)
    let secondEngine = SSOSessionChanges.forSDK(sdk)
    XCTAssertTrue(firstEngine === secondEngine)
    XCTAssertFalse(firstEngine === SSOSessionChanges.forSDK(NSObject()))
    let started = expectation(description: "exchange started")
    let completed = expectation(description: "logout and next login completed")
    var finishExchange: CheckedContinuation<Void, Never>?
    var changes = [String]()
    firstEngine.enqueue {
      await withCheckedContinuation { continuation in
        finishExchange = continuation
        started.fulfill()
      }
      changes.append("first user")
    }
    await fulfillment(of: [started], timeout: 2)
    secondEngine.enqueue { changes.append("logout") }
    secondEngine.enqueue {
      changes.append("next user")
      completed.fulfill()
    }
    finishExchange?.resume()
    await fulfillment(of: [completed], timeout: 2)
    XCTAssertEqual(changes, ["first user", "logout", "next user"])
  }

  @MainActor
  func testDisposingPlatformViewReleasesItsChildAndPreservesHostStyle() async throws {
    let host = UIViewController()
    let window = UIWindow(frame: UIScreen.main.bounds)
    window.rootViewController = host
    window.overrideUserInterfaceStyle = .light
    window.isHidden = false
    for id in 0..<3 {
      var platformView: OctopusPlatformView? = OctopusPlatformView(frame: .zero, viewId: Int64(id), args: nil, eventEmitter: OctopusEventEmitter())
      let container = try XCTUnwrap(platformView?.view() as? SafeHostingContainerView)
      host.view.addSubview(container)
      let child = UIHostingController(rootView: AnyView(EmptyView()))
      container.mount(child, themeMode: "dark")
      XCTAssertEqual(host.children.count, 1)
      XCTAssertEqual(window.overrideUserInterfaceStyle, .light)
      XCTAssertEqual(child.overrideUserInterfaceStyle, .dark)
      container.removeFromSuperview()
      XCTAssertTrue(child.parent === host) // A temporarily hidden route retains its state.
      platformView = nil
      await withCheckedContinuation { continuation in
        DispatchQueue.main.async { continuation.resume() }
      }
      XCTAssertTrue(host.children.isEmpty)
      XCTAssertNil(child.view.superview)
    }
  }

  @MainActor
  func testURLFromAnUnidentifiedViewNeverUsesASiblingsHandler() {
    let firstEngine = OctopusEventEmitter()
    let secondEngine = OctopusEventEmitter()
    var firstEvents = [String]()
    var secondEvents = [String]()
    firstEngine.setEventSink { firstEvents.append(($0 as? [String: Any])?["event"] as? String ?? "") }
    secondEngine.setEventSink { secondEvents.append(($0 as? [String: Any])?["event"] as? String ?? "") }
    let first = SafeHostingContainerView(viewId: 0, args: ["interceptUrls": true], eventEmitter: firstEngine)
    let second = SafeHostingContainerView(viewId: 0, args: ["interceptUrls": true], eventEmitter: secondEngine)
    let native = SafeHostingContainerView(viewId: 1, args: nil, eventEmitter: secondEngine)
    let window = UIWindow(frame: UIScreen.main.bounds)
    let views = [first, second, native]
    // UIKit attaches the new route and detaches the covered platform view.
    window.addSubview(first)
    XCTAssertTrue(SafeHostingContainerView.urlTarget(in: views) === first)
    window.addSubview(second)
    // Both keyboard and VoiceOver activation yield only the URL. Never call
    // the other host while both views are attached.
    XCTAssertNil(SafeHostingContainerView.urlTarget(in: views))
    first.removeFromSuperview()
    XCTAssertTrue(SafeHostingContainerView.urlTarget(in: views) === second)
    first.requestBack()
    SafeHostingContainerView.urlTarget(in: views)?.requestURL(URL(string: "https://example.org")!)
    XCTAssertEqual(firstEvents, ["backRequested"])
    XCTAssertEqual(secondEvents, ["navigateToUrl"])
    second.removeFromSuperview()
    window.addSubview(first)
    XCTAssertTrue(SafeHostingContainerView.urlTarget(in: views) === first)
    window.addSubview(native)
    XCTAssertNil(SafeHostingContainerView.urlTarget(in: views))
    first.removeFromSuperview()
    XCTAssertNil(SafeHostingContainerView.urlTarget(in: views))
  }

  @MainActor
  func testBridgeTimeoutAndLateReplyDoNotSettleNextSignature() async throws {
    let plugin = OctopusSDKFlutterPlugin()
    let sign = plugin.makeBridgeSigner(providerId: "editor", timeout: 0.05)
    var firstReplyId: String?
    _ = plugin.onListen(withArguments: nil) { event in
      guard let data = event as? [String: Any], let replyId = data["replyId"] as? String else { return }
      XCTAssertEqual(data["requestId"] as? String, "editor")
      if let firstReplyId {
        XCTAssertNotEqual(replyId, firstReplyId)
        for (id, token) in [(firstReplyId, "stale"), (replyId, "current")] {
          plugin.handle(FlutterMethodCall(methodName: "provideBridgeToken",
                                         arguments: ["requestId": id, "token": token])) { _ in }
        }
      } else {
        firstReplyId = replyId
      }
    }
    let timedOut = try await sign("first")
    XCTAssertNil(timedOut)
    let next = try await sign("next")
    XCTAssertEqual(next, "current")
    _ = plugin.onCancel(withArguments: nil)
  }

  @MainActor
  func testStoppingCancelsParkedAndFutureInvocationsOfOldSigner() async {
    let plugin = OctopusSDKFlutterPlugin()
    let sign = plugin.makeBridgeSigner(providerId: "editor", timeout: 0.1)
    var requests = 0
    _ = plugin.onListen(withArguments: nil) { event in
      guard let data = event as? [String: Any], data["event"] as? String == "bridgeTokenRequest" else { return }
      requests += 1
      plugin.handle(FlutterMethodCall(methodName: "stop", arguments: nil)) { _ in }
    }
    for _ in 0..<2 {
      do {
        _ = try await sign("fingerprint")
        XCTFail("Expected cancellation")
      } catch {
        XCTAssertTrue(error is CancellationError)
      }
    }
    XCTAssertEqual(requests, 1)
    _ = plugin.onCancel(withArguments: nil)
  }

  func testBridgeServerFailureUsesStatusErrorWithoutAnInventedHTTPStatus() {
    let result = OctopusSDKFlutterPlugin.encodeClientPostError(.serverError)
    XCTAssertEqual(result["kind"] as? String, "statusError")
    XCTAssertEqual(result["code"] as? Int, -1)
    XCTAssertNil(result["errors"])
    let cancelled = OctopusSDKFlutterPlugin.encodeClientPostError(.other(CancellationError()))
    XCTAssertEqual(cancelled["kind"] as? String, "statusError")
    XCTAssertEqual(OctopusSDKFlutterPlugin.encodeClientPostError(.validation([]))["kind"] as? String,
                   "invalidArguments")
  }

  @MainActor
  func testRefusedPresentationReportsAnErrorOnce() async {
    class RefusingPresenter: UIViewController {
      var attempted = false
      override func present(_ controller: UIViewController, animated: Bool, completion: (() -> Void)? = nil) {
        attempted = true // UIKit may decline presentation without calling completion.
      }
    }
    let presenter = RefusingPresenter()
    let window = UIWindow(frame: .init(x: 0, y: 0, width: 100, height: 100))
    window.addSubview(presenter.view)
    let editor = DismissReportingHostingController(rootView: EmptyView())
    let failed = expectation(description: "Presentation refusal")
    var calls = 0
    OctopusCreatePostPresenter.presentEditor(editor, from: presenter) { result in
      calls += 1
      XCTAssertEqual((result as? FlutterError)?.code, "NO_PRESENTER")
      failed.fulfill()
    }
    await fulfillment(of: [failed], timeout: 1)
    XCTAssertTrue(window.subviews.contains(presenter.view))
    XCTAssertTrue(presenter.attempted)
    editor.onDismiss?()
    XCTAssertEqual(calls, 1)
  }

  private func perLanguage(_ texts: [(String, String)], defaultLanguage: String) -> [String: Any] {
    [
      "type": "perLanguage",
      "texts": texts.map { ["language": $0.0, "text": $0.1] },
      "defaultLanguage": defaultLanguage,
    ]
  }

  /// The bridge reads an underscore as a hyphen and keeps a script, as the Android bridge does.
  func testLocalizedTextReadsAnUnderscoreAsAHyphen() throws {
    let label = try XCTUnwrap(OctopusLocalizedTextWire.decode(
      perLanguage([("pt_BR", "Ler"), ("zh_Hant_TW", "閱讀")], defaultLanguage: "pt_BR")))
    XCTAssertEqual(label.defaultLanguageCode, "pt-BR")
    XCTAssertEqual(label.textsByLanguageCode, ["pt-BR": "Ler", "zh-Hant-TW": "閱讀"])
  }

  /// Two tags giving the same locale are a duplicate, never a crash nor a dropped text.
  func testLocalizedTextTwoTagsOfOneLocaleAreADuplicate() {
    XCTAssertThrowsError(try OctopusLocalizedTextWire.decode(
      perLanguage([("en-US", "Read"), ("en_US", "Read it")], defaultLanguage: "en-US"))
    ) { error in
      let validation = error as? OctopusLocalizedText.ValidationError
      XCTAssertEqual(validation?.kind, .duplicateLanguage)
      XCTAssertEqual(validation?.languageCode, "en-US")
    }
  }

  /// The undetermined language `und` names no language: the native SDK refuses it, as Android's
  /// `Locale.forLanguageTag` does.
  func testLocalizedTextUndIsEmptyLanguage() {
    for tag in ["und", "und_FR"] {
      XCTAssertThrowsError(try OctopusLocalizedTextWire.decode(
        perLanguage([(tag, "Read"), ("en", "Read")], defaultLanguage: "en")), tag
      ) { error in
        XCTAssertEqual((error as? OctopusLocalizedText.ValidationError)?.kind, .emptyLanguage, tag)
      }
    }
  }

  /// Tags without a language that give equal locales are reported as the native SDK reports
  /// them, not as a duplicate.
  func testLocalizedTextTagsWithoutALanguageAreEmptyLanguage() {
    XCTAssertThrowsError(try OctopusLocalizedTextWire.decode(
      perLanguage([("und", "a"), ("UND", "b"), ("en", "c")], defaultLanguage: "en"))
    ) { error in
      let validation = error as? OctopusLocalizedText.ValidationError
      XCTAssertEqual(validation?.kind, .emptyLanguage)
      XCTAssertNil(validation?.languageCode)
    }
  }

  /// A native refusal reaches Dart as INVALID_LOCALIZED_TEXT with the Dart kind name.
  func testLocalizedTextRefusalIsEncodedForDart() {
    XCTAssertThrowsError(try OctopusLocalizedTextWire.decode(
      perLanguage([("en", "Read")], defaultLanguage: "fr"))
    ) { error in
      guard let validation = error as? OctopusLocalizedText.ValidationError else {
        return XCTFail("unexpected \(error)")
      }
      let flutterError = OctopusLocalizedTextWire.flutterError(validation)
      XCTAssertEqual(flutterError.code, "INVALID_LOCALIZED_TEXT")
      let details = flutterError.details as? [String: Any]
      XCTAssertEqual(details?["kind"] as? String, "defaultLanguageMissing")
      XCTAssertEqual(details?["languageCode"] as? String, "fr")
    }
  }
}
