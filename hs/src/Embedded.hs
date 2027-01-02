{-# LANGUAGE GHC2024           #-}
{-# LANGUAGE OverloadedStrings #-}
{-# LANGUAGE TemplateHaskell   #-}

-- | Every sub-app's static assets, embedded once.
module Embedded
  ( staticApp
  ) where

import Language.Haskell.TH.Syntax (addDependentFile)
import Network.Wai (Application)
import Network.Wai.Application.Static qualified as Static
import WaiAppStatic.Storage.Embedded (mkSettings)
import WaiAppStatic.Types (MaxAge (NoStore), StaticSettings, ssMaxAge)

import Todo.Static qualified as Todo

-- | Every sub-app's assets, embedded once.
--
-- The splice has to live where the contributions are imported — Template
-- Haskell's stage restriction lets a splice reference imported names only — so a
-- feature declares its entries and sources (see "Todo.Static") and the embedding
-- happens here, with @NoStore@: a compile-time copy changes with every edit, so
-- a cached one is always the wrong one.
--
-- Kept out of "Site" so editing a route or view does not re-run this splice.
staticSettings :: StaticSettings
staticSettings =
  ( $( do
        mapM_ addDependentFile Todo.assetSources
        mkSettings (concat <$> sequenceA [Todo.assetEntries])
     )
      { ssMaxAge = NoStore }
  )

-- | Serves 'staticSettings' at the paths its entries are keyed by.
staticApp :: Application
staticApp = Static.staticApp staticSettings
