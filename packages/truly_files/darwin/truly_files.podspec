# truly_files on the iPhone and the Mac through CocoaPods, for a build with
# Swift Package Manager off (Package.swift is the same code).
Pod::Spec.new do |s|
  s.name             = 'truly_files'
  s.version          = '0.1.0'
  s.summary          = 'Truly Suite Files: folders the user opened, kept across launches.'
  s.homepage         = 'https://trulysuite.com'
  s.license          = { :type => 'Proprietary' }
  s.author           = { 'Truly Suite' => 'trulysuite.com' }
  s.source           = { :path => '.' }
  s.source_files     = 'truly_files/Sources/truly_files/**/*.swift'
  s.resource_bundles = { 'truly_files_privacy' => ['truly_files/Sources/truly_files/PrivacyInfo.xcprivacy'] }
  s.ios.dependency 'Flutter'
  s.osx.dependency 'FlutterMacOS'
  s.ios.deployment_target = '15.0'
  s.osx.deployment_target = '12.0'
  s.swift_version    = '5.0'
end
